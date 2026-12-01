package com.helloai.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 仓库修改意图分析配置（`G-059`）。
 *
 * <p>对应前缀 {@code helloai.intent}。意图分析只用于「提示 / 预填 / 澄清」，
 * **不直接产生可派发的 git 任务**（确定性入口是 `/git-change`）。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "helloai.intent")
public class GitChangeIntentProperties {

    /**
     * MODIFY_REPO 预填阈值（0~1）。默认 0.7。
     *
     * <p>低于阈值 ⇒ 结果降级为 `AMBIGUOUS` 并走结构化追问；调阈值不改变输出契约。</p>
     */
    private double gitChangeThreshold = 0.7;
}