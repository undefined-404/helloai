package com.helloai.api.controller;

import com.helloai.api.dto.project.ProjectSelectableVO;
import com.helloai.common.base.R;
import com.helloai.core.agent.service.ProjectCatalogService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** GT-14-F2：工作台可选项目（只读；仅登录，不新增权限码）。 */
@RestController
@RequestMapping("/api/projects")
@RequiredArgsConstructor
public class ProjectController {

    private final ProjectCatalogService projectCatalogService;

    @GetMapping("/selectable")
    public R<List<ProjectSelectableVO>> selectable() {
        List<ProjectSelectableVO> rows = projectCatalogService.listSelectable().stream()
                .map(p -> new ProjectSelectableVO(p.id(), p.name(), p.repoUrl(), p.defaultBranch(), p.workspaceId()))
                .toList();
        return R.ok(rows);
    }
}
