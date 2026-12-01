# Psy Qwen2.5-7B 四分类模型

本目录包含可导入 Ollama 的单文件 GGUF，以及重新导出和训练所需的代码。模型接收一段中文文本，输出「正常」「焦虑」「低落」或「高风险」。

| 路径 | 内容 |
| --- | --- |
| `ollama/psy-qwen2.5-7b-q4_k_m.gguf` | 已合并 LoRA 的 Q4_K_M 模型，4,683,073,632 字节 |
| `ollama/Modelfile` | Ollama 导入配置，自动为输入加上训练时的分类指令 |
| `reproduce/adapter/` | 所选检查点的 LoRA 权重、配置和分词器 |
| `reproduce/run_qlora.py` | 原训练和测试脚本 |
| `reproduce/training_metrics.json` | 原始训练记录 |
| `reproduce/export_gguf.py` | 合并 LoRA、导出 F16 GGUF 并量化为 Q4_K_M |
| `reproduce/requirements.txt` | Python 依赖版本 |

## 下载模型权重

从[夸克网盘](https://pan.quark.cn/s/75398529a827)下载，提取码为 `7ng2`。

下载后，将 `psy-qwen2.5-7b-q4_k_m.gguf` 放在本目录的 `ollama/` 下，与 `Modelfile` 放在一起。

GGUF 的 SHA-256 为 `56fba93386508a029be6be91b7716b2ff8ac3caaadbe21ee0bdfe54c8a54367`。

## 在 Ollama 中运行

安装并启动 [Ollama](https://ollama.com/download/windows)。在本目录打开 PowerShell，运行以下命令。导入时请将 Modelfile 和 GGUF 放在同一个目录。

```powershell
ollama create psy-qwen -f .\ollama\Modelfile
ollama run psy-qwen "最近总担心工作会出错，晚上也睡不踏实。"
```

直接输入待分类文本即可。模型已有完整权重，部署无需另外准备基座和适配器。

## 重新导出 GGUF

导出无需数据集。准备原始 Qwen2.5-7B-Instruct 的本地 Hugging Face 格式快照、Python 3.10、llama.cpp 的转换脚本和 Windows 量化工具。本次转换器使用 llama.cpp 提交 `8d60873dfb8619f2b5ed31adfbab07cccb40db5c`，量化工具使用 [b11446](https://github.com/ggml-org/llama.cpp/releases/tag/b11446)。

```powershell
python -m pip install torch==2.9.0 --index-url https://download.pytorch.org/whl/cu128
python -m pip install -r .\reproduce\requirements.txt

$base = "$env:USERPROFILE\.cache\modelscope\models\Qwen--Qwen2.5-7B-Instruct\snapshots\master"
python .\reproduce\export_gguf.py `
  --base $base `
  --converter 'D:\tools\llama.cpp\convert_hf_to_gguf.py' `
  --quantizer 'D:\tools\llama-bin\llama-quantize.exe' `
  --output .\reproduced-q4_k_m.gguf
```

按实际位置修改三个工具和模型路径。合并和转换会临时写入约 35 GB，成功后保留指定的 GGUF。

## 重新训练

将你已有的划分放在 `PSY_ARTIFACT_DIR/splits/` 下。训练读取 `train.jsonl` 和 `validation.jsonl`，比较评估读取 `test.jsonl`。每行需要 `instruction`、`input` 和 `output` 字段。包内不含数据集或划分文件。

训练脚本从上文 `$base` 所示的本地缓存路径载入基座。如果基座在其他位置，可在脚本中调整 `BASE`。使用支持 BF16 的 NVIDIA GPU，从本目录执行以下命令，将新产物写到单独目录。

```powershell
$env:PSY_ARTIFACT_DIR = Join-Path (Get-Location) 'retraining'
python .\reproduce\run_qlora.py train `
  --epochs 10 --patience 3 --min-delta 0.001 `
  --selection-metric accuracy --batch-size 12 --eval-batch-size 24 `
  --checkpoints .\retraining\checkpoints
```

本次训练在第 4 轮停止，以验证集四选一准确率选中第 1 轮的 `checkpoint-68`。该轮验证准确率和 Macro-F1 均为 1.0。记录来自训练过程的验证集。
