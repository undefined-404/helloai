package com.helloai.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 工作区串行租约配置（`GT-14-C`）——对应前缀 {@code helloai.workspace.lease}。
 *
 * <p><b>TTL 的语义是「多久没续租就当持有者已死」</b>，不是任务执行时长上限：对账任务
 * 每轮为仍非终态任务续租，正常执行的任务不会被回收；进程退出 / 整机重启后才到期，
 * 由巡检软删并让排队任务接续。故默认取 10 分钟——远大于一轮巡检间隔（30s），
 * 又能在一个调度周期停摆时尽快释放。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "helloai.workspace.lease")
public class WorkspaceLeaseProperties {

    /** 租约时长（秒，默认 600）；到期未续租视为持有者失联。 */
    private long ttlSeconds = 600L;

    /** 单轮巡检最多处理的租约数（默认 200）；防单轮占满调度线程。 */
    private int batchLimit = 200;
}
