package com.example.mental;
import java.util.List;
import jakarta.validation.constraints.*;
/** 外部模型、知识服务与 API 共用的明确数据契约。 */
public final class Contracts {
 private Contracts() {}
 public enum Risk { NORMAL, LOW, HIGH, UNKNOWN }
 public enum Intent { CHAT, CONSULT, RISK }
 public record Request(@NotBlank @Size(max=100) String sessionId,
                       @NotBlank @Size(max=4000) String message) {}
 public record Assessment(Risk risk, Intent intent, double confidence) {}
 public record Hit(String id, String text, String source, double score) {}
 public record Search(String query, int topK) {}
 public record SearchResult(List<Hit> hits) {}
 public record Event(String type, Object data) {}
 /** LoRA 推理服务的替换点：训练过程与权重不属于本项目。 */
 public interface RiskClassifier { Assessment classify(String text); }
 public interface IntentRouter { Intent route(String text); }
 /** 可由 Chroma + Embedding 服务实现；不包含任何知识库内容。 */
 public interface KnowledgePort { List<Hit> search(String query); }
 public record AlertStatus(String status, String eventId) {}
 public interface AlertPort {
   String notifyRisk(String eventId, String sessionId);
   default boolean configured() { return true; }
 }
}

