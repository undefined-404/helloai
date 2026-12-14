package com.helloai.core.agent.service;

/**
 * 项目生命周期（`GT-14-F1`）：目前只有「下架」一个动作。
 *
 * <h2>★为什么是管理员动作，而不是用户的「删除我的项目」</h2>
 * <p>{@code project} 一个归一化 {@code repo_url} 一行，<b>全局共享</b>：用户 A 绑定了仓库 X、
 * 用户 B 也绑定了 X，两者用的是<b>同一行</b> {@code project}。所以「软删」在语义上只能是
 * <b>运营级下架</b>——它会让 X 下所有 {@code workspace-{W}} 在保留期后被回收，A 和 B 一起受影响。</p>
 * <p>若做成用户级「删掉我的项目」，就必须先有「用户 ↔ 项目」的关系表（谁在用、删谁的），
 * 而本计划不建该表。因此：</p>
 * <ul>
 *   <li>入口只挂 admin 端点（{@code system:manage}）；</li>
 *   <li>工作台的项目列表<b>不提供</b>删除按钮——用户能做的只有「不选它」与「释放自己的任务」。</li>
 * </ul>
 */
public interface ProjectLifecycleService {

    /**
     * 下架项目（软删）。
     *
     * <p><b>fail-close</b>：项目下任一工作区仍有活跃租约或非终态任务 ⇒ 拒绝（{@code 400}），
     * 不允许「先下架、等它跑完」——下架后新任务不该再进来，而存量任务的租约是它继续跑的依据；
     * 两者同时成立只有一个办法：先释放，再下架。</p>
     *
     * @param projectId 项目 id
     * @return 该项目下受影响（将在保留期后被回收）的工作区数量，供调用方回显
     * @throws com.helloai.common.base.BizException 项目不存在 / 已下架 / 仍有任务占用
     */
    int retire(Long projectId);
}
