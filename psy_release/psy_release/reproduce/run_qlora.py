# Qwen2.5 生成式监督四分类。train 训练，compare 测自由生成，
# compare-choices 测限定四选一。

import argparse
import json
import math
import os
from collections import Counter
from pathlib import Path

# 在导入 Transformers 前设好。此项目使用 PyTorch 和本地缓存模型，
# 避免加载当前环境中与 NumPy 冲突的 TensorFlow，也避免访问 Hugging Face。
os.environ.setdefault("USE_TF", "0")
os.environ.setdefault("HF_HUB_OFFLINE", "1")

import torch
from datasets import Dataset
from peft import LoraConfig, PeftModel
from transformers import AutoModelForCausalLM, AutoTokenizer, BitsAndBytesConfig, TrainerCallback
from trl import SFTConfig, SFTTrainer

# 脚本从产物目录读取 splits 和 adapter，并把训练日志及评估结果写回这里。
# 设置 PSY_ARTIFACT_DIR 可以直接使用之前实验的产物。
ROOT = Path(os.environ.get("PSY_ARTIFACT_DIR", Path(__file__).resolve().parent)).resolve()
BASE = Path.home() / ".cache/modelscope/models/Qwen--Qwen2.5-7B-Instruct/snapshots/master"
LABELS = ("正常", "焦虑", "低落", "高风险")
# 每个注意力块只给 Key 和 Value 两个投影加 LoRA。
TARGETS = ("k_proj", "v_proj")
MAX_LENGTH = 128
SEED = 42


class ValidationLossEarlyStopping(TrainerCallback):
    def __init__(self, patience, min_delta):
        self.patience = patience
        self.min_delta = min_delta
        self.reference_loss = math.inf
        self.rounds_without_improvement = 0
        self.triggered = False

    def on_evaluate(self, args, state, control, metrics, **kwargs):
        loss = metrics["eval_loss"]
        if not math.isfinite(loss):
            raise ValueError(f"Non-finite validation loss at step {state.global_step}: {loss}")
        if loss < self.reference_loss - self.min_delta:
            self.reference_loss = loss
            self.rounds_without_improvement = 0
        else:
            self.rounds_without_improvement += 1
            if self.rounds_without_improvement >= self.patience:
                self.triggered = True
                control.should_training_stop = True
                print(f"Early stopping at epoch {state.epoch:g}: validation loss plateaued", flush=True)
        return control


class ClassificationTrainer(SFTTrainer):
    def __init__(self, *args, validation_rows, choice_batch_size, **kwargs):
        super().__init__(*args, **kwargs)
        self.validation_rows = validation_rows
        self.validation_labels = [row["output"] for row in validation_rows]
        self.choice_batch_size = choice_batch_size

    def evaluation_loop(self, *args, metric_key_prefix="eval", **kwargs):
        output = super().evaluation_loop(*args, metric_key_prefix=metric_key_prefix, **kwargs)
        # 在 Trainer 记录指标、触发回调和选检查点前，补上四选一分类指标。
        predictions = choose(
            self.model_wrapped, self.processing_class, self.validation_rows, self.choice_batch_size, "validation choices"
        )
        validation_scores = scores(self.validation_labels, predictions)
        for name in ("accuracy", "macro_f1"):
            output.metrics[f"{metric_key_prefix}_{name}"] = validation_scores[name]
        return output


def read_split(name):
    return [json.loads(line) for line in (ROOT / "splits" / f"{name}.jsonl").read_text(encoding="utf-8").splitlines()]


def prompt(row):
    # 训练和测试共用同一提示词格式。真实标签单独放在训练目标中。
    return [{"role": "user", "content": f'{row["instruction"]}\n\n{row["input"]}'}]


def load_base():
    return AutoModelForCausalLM.from_pretrained(
        BASE,
        local_files_only=True,
        dtype=torch.bfloat16,
        device_map={"": 0},
        attn_implementation="sdpa",
        # 基座权重以 4-bit NF4 装入显存；矩阵乘法使用 BF16。
        # 双重量化会进一步压缩存储量化尺度所需的空间。
        quantization_config=BitsAndBytesConfig(
            load_in_4bit=True,
            bnb_4bit_quant_type="nf4",
            bnb_4bit_use_double_quant=True,
            bnb_4bit_compute_dtype=torch.bfloat16,
        ),
    )


def training_data(rows, tokenizer):
    # 将四分类改写成监督式对话。用户消息是输入，助手消息是唯一的目标标签。
    examples = [
        {"prompt": prompt(row), "completion": [{"role": "assistant", "content": row["output"]}]}
        for row in rows
    ]
    # 先检查完整对话的 token 长度，避免截断时把标签裁掉。
    lengths = [len(tokenizer.apply_chat_template(row["prompt"] + row["completion"])) for row in examples]
    if max(lengths) > MAX_LENGTH:
        raise ValueError(f"Maximum example length {max(lengths)} exceeds {MAX_LENGTH}")
    print(f"Examples: {len(examples)}, maximum token length: {max(lengths)}", flush=True)
    return Dataset.from_list(examples)


def train(options):
    tokenizer = AutoTokenizer.from_pretrained(BASE, local_files_only=True)
    # 训练只使用 train 和 validation。test 留给训练完成后的对比。
    train_set = training_data(read_split("train"), tokenizer)
    validation_rows = read_split("validation")
    validation_set = training_data(validation_rows, tokenizer)
    model = load_base()
    model.config.use_cache = False
    early_stopping = ValidationLossEarlyStopping(options.patience, options.min_delta)
    args = SFTConfig(
        output_dir=str(options.checkpoints),
        num_train_epochs=options.epochs,
        max_length=MAX_LENGTH,
        per_device_train_batch_size=options.batch_size,
        per_device_eval_batch_size=options.batch_size,
        # 累积两个小批次再更新一次权重。配合梯度检查点降低单步显存占用。
        gradient_accumulation_steps=2,
        gradient_checkpointing=True,
        gradient_checkpointing_kwargs={"use_reentrant": False},
        bf16=True,
        eos_token="<|im_end|>",
        # 只对助手目标（标签及结束符）计算训练损失，忽略用户提示词。
        completion_only_loss=True,
        learning_rate=2e-4,
        lr_scheduler_type="cosine",
        warmup_ratio=0.05,
        optim="adamw_torch",
        # 每轮评估和保存。训练结束后自动载入所选验证指标最好的检查点。
        eval_strategy="epoch",
        save_strategy="epoch",
        save_only_model=True,
        save_total_limit=2,
        load_best_model_at_end=True,
        metric_for_best_model=f"eval_{options.selection_metric}",
        greater_is_better=options.selection_metric != "loss",
        prediction_loss_only=True,
        logging_steps=5,
        seed=SEED,
        report_to="none",
        disable_tqdm=True,
    )
    trainer = ClassificationTrainer(
        model=model,
        args=args,
        train_dataset=train_set,
        eval_dataset=validation_set,
        processing_class=tokenizer,
        validation_rows=validation_rows,
        choice_batch_size=options.eval_batch_size,
        callbacks=[early_stopping],
        # PEFT 冻结基座。每个 K/V 投影只训练一对秩为 8 的 LoRA 矩阵。
        peft_config=LoraConfig(
            r=8, lora_alpha=16, lora_dropout=0.05, target_modules=list(TARGETS), task_type="CAUSAL_LM"
        ),
    )
    # 检查基座确实是 4-bit，且每个注意力块的 K/V 各有两组可训练 LoRA 参数张量。
    trainable = [(name, p.numel()) for name, p in trainer.model.named_parameters() if p.requires_grad]
    assert model.is_loaded_in_4bit
    assert len(trainable) == model.config.num_hidden_layers * len(TARGETS) * 2
    assert all(name.split(".")[-4] in TARGETS and ".lora_" in name for name, _ in trainable)
    trainer.model.print_trainable_parameters()
    result = trainer.train()
    validation_history = [entry for entry in trainer.state.log_history if "eval_loss" in entry]
    best_checkpoint = Path(trainer.state.best_model_checkpoint)
    best_step = int(best_checkpoint.name.rsplit("-", 1)[-1])
    selected = next(entry for entry in validation_history if entry["step"] == best_step)
    # 保存所选检查点的 LoRA 适配器；推理时仍需加载原始基座。
    trainer.save_model(str(ROOT / "adapter"))
    history = {
        "trainable_parameters": sum(count for _, count in trainable),
        "best_checkpoint": best_checkpoint.name,
        "selection_metric": options.selection_metric,
        "selected_epoch": selected["epoch"],
        "selected_validation_metrics": {name: selected[f"eval_{name}"] for name in ("loss", "accuracy", "macro_f1")},
        "best_validation_loss": min(entry["eval_loss"] for entry in validation_history),
        "epochs_requested": options.epochs,
        "epochs_completed": len(validation_history),
        "stop_reason": "validation_loss_plateau" if early_stopping.triggered else "epoch_limit",
        "patience": options.patience,
        "min_delta": options.min_delta,
        "batch_size": options.batch_size,
        "gradient_accumulation_steps": args.gradient_accumulation_steps,
        "targets": TARGETS,
        "training_metrics": result.metrics,
        "history": trainer.state.log_history,
    }
    (ROOT / "training_metrics.json").write_text(json.dumps(history, indent=2), encoding="utf-8")


@torch.inference_mode()
def infer(model, tokenizer, rows, batch_size, name):
    model.eval()
    model.config.use_cache = True
    # 批量生成时从左侧补齐，让每条提示的最后一个真实 token 对齐。
    tokenizer.padding_side = "left"
    answers = []
    for start in range(0, len(rows), batch_size):
        batch = rows[start:start + batch_size]
        inputs = tokenizer.apply_chat_template(
            [prompt(row) for row in batch],
            add_generation_prompt=True,
            tokenize=True,
            padding=True,
            return_dict=True,
            return_tensors="pt",
        ).to("cuda:0")
        generated = model.generate(
            **inputs,
            max_new_tokens=12,
            # 贪心解码，每一步选择概率最高的 token。
            do_sample=False,
            temperature=None,
            top_p=None,
            top_k=None,
            use_cache=True,
            pad_token_id=tokenizer.pad_token_id,
        )
        # generate 返回输入加新 token。按输入宽度切片，只解码模型回答。
        answers.extend(tokenizer.batch_decode(generated[:, inputs["input_ids"].shape[1]:], skip_special_tokens=True))
        print(f"{name}: {len(answers)}/{len(rows)}", flush=True)
    return answers


def scores(gold, generated):
    # 只去掉首尾空白，整条回答必须恰好等于某个标签。额外解释计为无效输出。
    predicted = [answer.strip() if answer.strip() in LABELS else "无效输出" for answer in generated]
    counts = Counter(zip(gold, predicted))
    confusion = {label: {prediction: counts[label, prediction] for prediction in (*LABELS, "无效输出")} for label in LABELS}
    # 混淆矩阵的行是真实标签、列是预测标签。Macro-F1 对四类 F1 等权求平均。
    per_class = {}
    for label in LABELS:
        tp = counts[label, label]
        precision = tp / predicted.count(label) if label in predicted else 0.0
        support = gold.count(label)
        recall = tp / support if support else 0.0
        per_class[label] = {
            "precision": precision,
            "recall": recall,
            "f1": 2 * precision * recall / (precision + recall) if tp else 0.0,
            "support": support,
        }
    correct = sum(counts[label, label] for label in LABELS)
    return {
        "accuracy": correct / len(gold),
        "correct": correct,
        "macro_f1": sum(item["f1"] for item in per_class.values()) / len(LABELS),
        "invalid_outputs": predicted.count("无效输出"),
        "per_class": per_class,
        "confusion": confusion,
    }


def compare(options):
    rows = read_split("test")
    gold = [row["output"] for row in rows]
    tokenizer = AutoTokenizer.from_pretrained(BASE, local_files_only=True)
    model = load_base()
    # 先测同一个 4-bit 基座，再挂载训练好的适配器复测。
    baseline = infer(model, tokenizer, rows, options.eval_batch_size, "base")
    adapted = PeftModel.from_pretrained(model, ROOT / "adapter")
    tuned = infer(adapted, tokenizer, rows, options.eval_batch_size, "adapter")
    results = {
        "n": len(rows),
        "decoding": "Greedy generation, max 12 new tokens; exact label after trimming whitespace.",
        "baseline": scores(gold, baseline),
        "qlora": scores(gold, tuned),
    }
    (ROOT / "comparison.json").write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    with (ROOT / "test_predictions.jsonl").open("w", encoding="utf-8") as stream:
        for index, (label, before, after) in enumerate(zip(gold, baseline, tuned), start=1):
            item = {"test_line": index, "label": label, "base": before, "qlora": after}
            stream.write(json.dumps(item, ensure_ascii=False) + "\n")
    print(json.dumps(results, ensure_ascii=True), flush=True)


@torch.inference_mode()
def choose(model, tokenizer, rows, batch_size, name):
    model.eval()
    predictions = []
    # 给每个候选标签拼上 Qwen 的回合结束符，按完整候选回答评分。
    continuation = {
        label: tokenizer.encode(label + "<|im_end|>", add_special_tokens=False)
        for label in LABELS
    }
    for start in range(0, len(rows), batch_size):
        batch = rows[start:start + batch_size]
        prompts = tokenizer.apply_chat_template([prompt(row) for row in batch], add_generation_prompt=True)
        candidate_scores = []
        for label, target in continuation.items():
            # 单独编码标签再拼接时，必须与完整对话的分词一致。
            combined = tokenizer.apply_chat_template([
                prompt(row) + [{"role": "assistant", "content": label}] for row in batch
            ])
            assert all(full[:len(prefix) + len(target)] == prefix + target for prefix, full in zip(prompts, combined))
            tokens = tokenizer.pad(
                {"input_ids": [prefix + target for prefix in prompts]},
                padding=True,
                padding_side="left",
                return_tensors="pt",
            ).to("cuda:0")
            # 左侧补齐的 token 不占真实位置编号，确保与未补齐时一致。
            positions = (tokens.attention_mask.cumsum(-1) - 1).clamp(min=0)
            # 只取末尾所需的 logits。位置 t 的输出用于预测位置 t+1 的 token，
            # 因此保留候选长度加 1 个位置，再去掉最后一个位置的输出。
            logits = model(**tokens, position_ids=positions, use_cache=False, logits_to_keep=len(target) + 1).logits
            step_scores = logits[:, :-1].float().log_softmax(dim=-1)
            target_ids = torch.tensor(target, device=step_scores.device).view(1, -1, 1)
            # 从词表概率里取出目标 token 的对数概率，相加得到整个候选的分数。
            log_prob = step_scores.gather(-1, target_ids.expand(len(batch), -1, -1)).squeeze(-1).sum(-1)
            candidate_scores.append(log_prob)
        # 每个样本选得分最高的标签，输出固定在四类之内。
        chosen = torch.stack(candidate_scores, dim=-1).argmax(dim=-1).tolist()
        predictions.extend(LABELS[index] for index in chosen)
        print(f"{name}: {len(predictions)}/{len(rows)}", flush=True)
    return predictions


def compare_choices(options):
    rows = read_split("test")
    gold = [row["output"] for row in rows]
    tokenizer = AutoTokenizer.from_pretrained(BASE, local_files_only=True)
    model = load_base()
    baseline = choose(model, tokenizer, rows, options.eval_batch_size, "base choices")
    tuned = choose(PeftModel.from_pretrained(model, ROOT / "adapter"), tokenizer, rows, options.eval_batch_size, "adapter choices")
    results = {
        "n": len(rows),
        "decoding": "Pick the label with highest summed log probability of the label tokens and end-of-turn token.",
        "baseline": scores(gold, baseline),
        "qlora": scores(gold, tuned),
    }
    (ROOT / "forced_choice_comparison.json").write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(results, ensure_ascii=True), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    # 第一个位置参数决定本次运行训练还是测试。
    stages = {"train": train, "compare": compare, "compare-choices": compare_choices}
    parser.add_argument("stage", choices=stages)
    parser.add_argument("--epochs", type=int, default=10, help="Maximum training epochs")
    parser.add_argument("--patience", type=int, default=3, help="Validation rounds without sufficient loss improvement")
    parser.add_argument("--min-delta", type=float, default=0.001, help="Required decrease in validation loss")
    parser.add_argument("--selection-metric", choices=("accuracy", "macro_f1", "loss"), default="accuracy")
    parser.add_argument("--batch-size", type=int, default=12)
    parser.add_argument("--eval-batch-size", type=int, default=24)
    parser.add_argument("--checkpoints", type=Path, default=ROOT.parent / "work" / "checkpoints")
    options = parser.parse_args()
    if options.stage == "train":
        if min(options.epochs, options.patience, options.batch_size, options.eval_batch_size) < 1:
            parser.error("--epochs, --patience, --batch-size and --eval-batch-size must be positive")
        if not math.isfinite(options.min_delta) or options.min_delta < 0:
            parser.error("--min-delta must be finite and non-negative")
    stages[options.stage](options)
