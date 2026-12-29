package io.harnessdg.ai.provider;

import io.harnessdg.ai.spi.AiGovernanceProvider;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class ExternalAiAgentProvider implements AiGovernanceProvider {
    @Override public String key() { return "external_ai_agent"; }
    @Override public String displayName() { return "外部 AI Agent / 管线扩展口"; }
    @Override public String description() { return "预留 SPI 扩展点：创建任务与目标数据集草稿并置为排队态，由外部 LLM Agent 或科研 Python 管线拉取源数据、回写结果并回调完成。"; }
    @Override public Set<String> supportedJobTypes() { return Set.of("DERIVED_DATASET", "MASTER_DATA"); }
    @Override public Map<String, Object> configSchema() {
        return Map.of("agent_endpoint", "可选：外部 Agent 标识", "prompt", "可选：治理指令说明");
    }

    @Override
    public GovernanceResult execute(GovernanceContext ctx) {
        var steps = List.of(GovernanceCsvSupport.trace("external_dispatch", "QUEUED", "已置为排队态，等待外部 Agent 回写结果并回调 /callback"));
        return new GovernanceResult(true, "", new byte[0], "", Map.of(
                "status", "WAITING_EXTERNAL_AGENT",
                "source_count", ctx.sources().size(),
                "instruction", "请通过 SDK 拉取源数据集，上传治理产物至目标草稿后调用 /ai/governance/jobs/{jobId}/callback"
        ), steps);
    }
}
