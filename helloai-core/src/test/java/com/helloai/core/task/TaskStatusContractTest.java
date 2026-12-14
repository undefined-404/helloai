package com.helloai.core.task;

import com.helloai.common.constant.TaskStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 任务主状态集合的冻结契约：枚举增删必须显式改动本表，防止「加一个值」顺带改变
 * 全仓 switch / 看板分组 / 终态集合的既有语义。
 */
@DisplayName("TaskStatus 集合契约")
class TaskStatusContractTest {

    @Test
    @DisplayName("主状态集合恰为七态（增删须显式改本断言）")
    void exactStatusSet() {
        List<String> names = Arrays.stream(TaskStatus.values())
                .map(Enum::name)
                .collect(Collectors.toList());

        assertThat(names).containsExactly(
                "PENDING",
                "PLANNING",
                "AWAITING_PLAN_CONFIRM",
                "QUEUED",
                "IN_PROGRESS",
                "DONE",
                "CANCELLED");
    }
}
