package com.helloai.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 拆解前工作区同步配置（`RT-3`）——对应前缀 {@code helloai.workspace.sync}。
 *
 * <p>{@code staleMinutes} 是「SYNCING 多久没完成可被重新认领」的回收阈值，不是同步耗时上限。
 * 正常 fetch 由 JGit 网络超时兜底；这里只处理进程在认领后退出 / 卡死留下的 SYNCING 行。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "helloai.workspace.sync")
public class WorkspaceSyncProperties {

    /** SYNCING 行超过该分钟数可被另一次同步认领（默认 10 分钟）。 */
    private long staleMinutes = 10L;
}
