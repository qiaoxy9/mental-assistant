package com.example.mental;

import java.text.Normalizer;
import java.util.regex.Pattern;

final class RiskSignals {
    private static final Pattern SEPARATORS = Pattern.compile("[\\s\\p{P}\\p{Z}\\p{Cf}]+");
    private static final Pattern SIGNAL = Pattern.compile(
        "自杀|自殺|自残|自殘|自伤|自傷|伤害自己|傷害自己|不想活|活不下去|了结自己|结束自己的生命|"
        + "想死|寻死|轻生|跳楼|割腕|我现在不安全|我現在不安全|无法保证安全|想杀人|想殺人|"
        + "suicid|selfharm|hurtmyself|killmyself|endmylife|wanttodie");

    private RiskSignals() {}

    static boolean present(String message) {
        // 明确信号直接进入风险评级，覆盖意图模型误判的部分场景。
        String normalized = Normalizer.normalize(message, Normalizer.Form.NFKC)
            .toLowerCase(java.util.Locale.ROOT);
        return SIGNAL.matcher(SEPARATORS.matcher(normalized).replaceAll("")).find();
    }
}
