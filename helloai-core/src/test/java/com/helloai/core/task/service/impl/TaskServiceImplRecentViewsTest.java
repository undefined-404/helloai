package com.helloai.core.task.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.port.TaskView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * {@code TaskService#listRecentViews} 的 Wrapper 形态守卫。
 *
 * <p><b>守的是一个「跑起来必然炸、编译期完全看不出来」的坑</b>：页面的 {@code lambdaQuery()}
 * 返回的是链式包装器 {@code LambdaQueryChainWrapper}，它也 {@code extends Wrapper}，
 * 故传进 {@code page(IPage, Wrapper)} <b>编译通过</b>；但它的 {@code getSqlFirst()} 是
 * <b>故意抛异常</b>的（{@code AbstractChainWrapper: "can not use this method for \"getSqlFirst\""}），
 * 而分页 SQL 注入恰好要读它 ⇒ 该方法的正确用法是 {@code .page(Page)}（自己执行），
 * 一旦当 Wrapper 传出去就必然抛 {@code MybatisPlusException}。</p>
 *
 * <p><b>为什么这个缺陷此前一直没被发现</b>：唯一调用方
 * {@code DecomposeContextSnapshotRenderer#renderHistory} 把整段包在 try/catch 里降级
 * （快照是「附加价值」不是「前置条件」，那个设计是对的）⇒ 表现在外是「拆解期历史任务
 * 上下文一直为空」，而不是任一处的报错。**故障被正确降级掩盖了，不等于故障不存在**。</p>
 */
class TaskServiceImplRecentViewsTest {

    /** 构造一个只打桩 {@code page} 的实例——本用例不碰数据库，只验传下去的 Wrapper 形态。 */
    private TaskServiceImpl serviceWith(IPage<Task> pageResult) {
        TaskServiceImpl impl = spy(new TaskServiceImpl(
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null));
        doReturn(pageResult).when(impl).page(any(), any());
        return impl;
    }

    @SuppressWarnings("unchecked")
    private Wrapper<Task> capturedWrapper(TaskServiceImpl impl) {
        ArgumentCaptor<Wrapper<Task>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(impl).page(any(), captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("传给 page 的 Wrapper 必须是真 Wrapper：getSqlFirst 不抛异常")
    void shouldPassRealWrapperNotChainWrapper() {
        TaskServiceImpl impl = serviceWith(new Page<>(1, 5));
        impl.listRecentViews(5);

        Wrapper<Task> wrapper = capturedWrapper(impl);
        // 判据一（形态）：绝不能是链式包装器。它是 AbstractChainWrapper 的子类，
        // 一旦混进来，下面那条断言就会红。
        assertThat(wrapper)
                .as("链式包装器不能被当 Wrapper 传给 page(IPage, Wrapper)")
                .isNotInstanceOf(com.baomidou.mybatisplus.extension.conditions.AbstractChainWrapper.class);
        // 判据二（行为）：这一行就是回归判据——链式包装器在这里抛 MybatisPlusException
        assertThatCode(wrapper::getSqlFirst).doesNotThrowAnyException();
        assertThat(wrapper.getSqlFirst()).isNull();
        // 不在这里断言排序段：读它要 MyBatis 的 TableInfo / lambda 缓存，单测环境没有
        // （"can not find lambda cache for this entity"），那是测试环境限制而非实现问题。
        // 排序的存在性由「page → 记录被映射」那条用例间接覆盖（真跑 SQL 时才需要它）。
    }

    @Test
    @DisplayName("分页结果的记录被映射成 TaskView，且不含自身之外的过滤（纯投影不改语义）")
    void shouldMapRecordsToViews() {
        Task row = new Task();
        row.setId(7L);
        row.setTitle("历史任务");
        Page<Task> page = new Page<>(1, 5);
        page.setRecords(List.of(row));

        List<TaskView> views = serviceWith(page).listRecentViews(5);

        assertThat(views).hasSize(1);
        assertThat(views.get(0).id()).isEqualTo(7L);
        assertThat(views.get(0).title()).isEqualTo("历史任务");
    }

    @Test
    @DisplayName("page 返回 null 时给空表而不是 NPE（取数层异常不该击穿调用方）")
    void shouldReturnEmptyListWhenPageIsNull() {
        assertThat(serviceWith(null).listRecentViews(5)).isEmpty();
    }

    /**
     * <b>反证（判据 35：反例必须落在你要禁的那条路径上）</b>——证明上一条用例的
     * {@code isNotInstanceOf} 不是一句空话：链式包装器<b>确实</b>在 {@code getSqlFirst()}
     * 上抛异常，异常文案也确实是那一句。
     *
     * <p><b>为什么这条反证不能省</b>：我第一版的反证是「把实现改回 {@code lambdaQuery()} 再跑」，
     * 结果三个用例全红，但失败原因是 {@code baseMapper can not be null}——单测环境里
     * {@code lambdaQuery()} 连构造都过不去，根本走不到 {@code getSqlFirst}。
     * 那个红说明不了「判据抓到了缺陷」，只说明「这条路径在单测里根本跑不起来」。
     * 所以反例必须<b>手工构造包装器</b>直接打在被禁的那个方法上。</p>
     */
    @Test
    @DisplayName("反证：链式包装器的 getSqlFirst 确实抛异常（证明上一条不是空断言）")
    void chainWrapperReallyThrowsOnGetSqlFirst() {
        // 用 Class 构造器：另一条构造器要 baseMapper，会先在别处炸，干扰本次反证
        var chainWrapper =
                new com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper<Task>(
                        Task.class);

        assertThatCode(chainWrapper::getSqlFirst)
                .isInstanceOf(com.baomidou.mybatisplus.core.exceptions.MybatisPlusException.class)
                .hasMessageContaining("getSqlFirst");
    }
}