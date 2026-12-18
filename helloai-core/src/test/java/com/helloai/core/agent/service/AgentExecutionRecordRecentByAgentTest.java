package com.helloai.core.agent.service;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.helloai.core.agent.entity.AgentExecutionRecord;
import com.helloai.core.agent.service.impl.AgentExecutionRecordServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Agent 详情页「最近执行」数据源：按 Agent 取最近 N 条（只读）。
 *
 * <p>stub 掉 {@code lambdaQuery()} 的链式 wrapper，隔离 MyBatis 与数据库，只验证
 * 过滤条件、倒序字段、LIMIT 上限与返回值。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AgentExecutionRecordService 按 Agent 最近执行查询")
class AgentExecutionRecordRecentByAgentTest {

    @Mock
    private LambdaQueryChainWrapper<AgentExecutionRecord> chain;

    private AgentExecutionRecordServiceImpl service;

    @BeforeEach
    void setUp() {
        service = spy(new AgentExecutionRecordServiceImpl());
        org.mockito.Mockito.lenient().doReturn(chain).when(service).lambdaQuery();
        org.mockito.Mockito.lenient().when(chain.eq(any(), any())).thenReturn(chain);
        org.mockito.Mockito.lenient().when(chain.orderByDesc(any(SFunction.class)))
                .thenReturn(chain);
        org.mockito.Mockito.lenient().when(chain.last(any())).thenReturn(chain);
    }

    @Test
    @DisplayName("agentId 为 null 或 limit ≤ 0 → 空列表且不查询")
    void shouldReturnEmptyWithoutQuery() {
        assertThat(service.listRecentByAgent(null, 10)).isEmpty();
        assertThat(service.listRecentByAgent(7L, 0)).isEmpty();
        assertThat(service.listRecentByAgent(7L, -1)).isEmpty();
        verify(service, never()).lambdaQuery();
    }

    @Test
    @DisplayName("按 agentId 过滤、创建时间倒序且 id 倒序兜底，LIMIT 截断到 50")
    void shouldQueryFilteredOrderedAndCapped() {
        when(chain.list()).thenReturn(List.of());

        assertThat(service.listRecentByAgent(7L, 100)).isEmpty();

        verify(chain).eq(any(), eq(7L));
        verify(chain, org.mockito.Mockito.times(2)).orderByDesc(
                any(com.baomidou.mybatisplus.core.toolkit.support.SFunction.class));
        verify(chain).last("LIMIT 50");
        verify(chain).list();
    }

    @Test
    @DisplayName("正常返回底层查询到的记录列表")
    void shouldReturnRecords() {
        AgentExecutionRecord record = new AgentExecutionRecord();
        record.setId(1L);
        record.setAgentId(7L);
        when(chain.list()).thenReturn(List.of(record));

        List<AgentExecutionRecord> result = service.listRecentByAgent(7L, 10);

        assertThat(result).containsExactly(record);
        verify(chain).last("LIMIT 10");
    }
}
