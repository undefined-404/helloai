package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.helloai.common.base.R;
import com.helloai.core.agent.service.ProjectLifecycleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 云端项目管理（`GT-14-F1`）。
 *
 * <h2>★为什么只有 admin，且没有「列表」</h2>
 * <p>「下架」是运营动作：{@code project} 一行被多个绑定同一仓库的用户共享，用户级删除会跨用户
 * 生效（详见 {@link ProjectLifecycleService} 类注释）。故本类挂在 {@code /api/admin} 下、权限
 * {@code system:manage}，且<b>不</b>提供用户侧删除入口。</p>
 * <p>「按当前用户可见的项目列表」属 `GT-14-F2`，届时按 {@code git_credential_binding} 的
 * {@code owner_id + repo_url} 过滤，<b>不复用</b>本类——两者权限面与数据面都不同。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/projects")
@RequiredArgsConstructor
public class AdminProjectController {

    private final ProjectLifecycleService projectLifecycleService;

    /**
     * 下架项目（软删）。
     *
     * <p>返回受影响的工作区数量：调用方据此知道「保留期后会有几个目录被回收」，
     * 而不是一个无信息量的 {@code true}。</p>
     *
     * @param id 项目 id
     * @return 受影响工作区数
     */
    @SaCheckPermission("system:manage")
    @PostMapping("/retire/{id}")
    public R<Integer> retire(@PathVariable Long id) {
        return R.ok(projectLifecycleService.retire(id));
    }
}
