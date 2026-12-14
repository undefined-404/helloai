// ============================================================
// Git 交付面板数据源（骨架阶段 = mock）
//
// ★ 接后端时只改本文件：把 getByTask() 里的 mockFor() 换成
//     return request.get(`/task/${taskId}/git-delivery`)
//   面板组件与 types/gitDelivery.ts 都不用动。
//
// 为什么 mock 放在 api 层而不是组件里：
//   组件里写死假数据，接后端时要同时改模板与脚本，容易把
//   「真实字段缺一个」这种事藏进调试过程；放这里只有一个替换点，
//   且能立刻看出还差哪些后端字段（见 types 里标 ★新增 的项）。
// ============================================================

import type { GitDelivery } from '@/types'

/** mock 延迟，让加载态可见（真实接口下由网络耗时自然产生） */
const MOCK_LATENCY = 320

const DIFF_CONTROLLER = [
  '@@ -0,0 +1,9 @@',
  '+package com.helloai.api.controller;',
  '+',
  '+/**',
  '+ * 交付面板只读聚合端点。',
  '+ * 读模型：不新增表，全部由 task / sub_task / git 现场组装。',
  '+ */',
  '+@RestController',
  '+@RequestMapping("/api/task/{taskId}/git-delivery")'
].join('\n')

const DIFF_VERIFIER = [
  '@@ -132,9 +132,14 @@ public final class AcceptanceVerifier {',
  '     private Status resolveStatus(int exitCode) {',
  '-        if (exitCode == 0) {',
  '-            return Status.PASSED;',
  '-        }',
  '-        return Status.FAILED;',
  '+        if (exitCode == 0) {',
  '+            return Status.PASSED;',
  '+        }',
  '+        // 124 = 超时：不是代码写错了，不能算「验收失败」',
  '+        if (exitCode == 124) {',
  '+            return Status.ENVIRONMENT_UNAVAILABLE;',
  '+        }',
  '+        return Status.FAILED;',
  '     }'
].join('\n')

const DIFF_PANEL = [
  '@@ -0,0 +1,10 @@',
  '+<script setup lang="ts">',
  "+import { ref } from 'vue'",
  "+import { gitDeliveryApi } from '@/api/gitDelivery'",
  "+import type { GitDelivery } from '@/types'",
  '+',
  '+const props = defineProps<{ taskId?: number | null }>()',
  '+const delivery = ref<GitDelivery | null>(null)',
  '+</script>'
].join('\n')

const FAIL_OUTPUT = [
  '[INFO] Running com.helloai.core.agent.runtime.git.AcceptanceVerifierTest',
  '[ERROR] Tests run: 7, Failures: 1, Errors: 0, Skipped: 0',
  '[ERROR] resolveStatus_timeoutExitCode_shouldNotBeFailed',
  '        expected: ENVIRONMENT_UNAVAILABLE',
  '          actual: FAILED',
  '[INFO] BUILD FAILURE',
  '[INFO] Total time:  41.208 s'
].join('\n')

const MOCK_READY: GitDelivery = {
  taskId: 1024,
  taskTitle: '给子任务补 Git 交付面板（四区只读）',
  state: 'READY_FOR_HUMAN',
  required: true,
  workspace: {
    projectName: 'HelloAI 平台主仓',
    repoUrl: 'https://gitee.com/yhzx/helloai.git',
    projectId: 3,
    workspaceId: 7,
    workspacePath: '/data/helloai/workspaces/workspace-7/repo',
    baseBranch: 'helloai/main',
    branch: 'helloai/t1024',
    headSha: '8f3c2a1d5e7b904c6a2f18d3b5e70c4a9d1f6b28',
    headSubject: 'feat(git): 交付面板四区骨架与只读数据装配',
    headAt: '2026-12-13T11:42:07+08:00',
    leaseOwner: 'task:1024',
    queuePosition: 1,
    queueTotal: 1
  },
  changes: {
    baseSha: '4b7e9d0f2c8a6315e9d47b20f1c8a3d5e6b7410c',
    mergedSha: '8f3c2a1d5e7b904c6a2f18d3b5e70c4a9d1f6b28',
    commitCount: 3,
    files: [
      {
        path: 'helloai-api/src/main/java/com/helloai/api/controller/TaskGitDeliveryController.java',
        changeType: 'A',
        additions: 86,
        deletions: 0,
        diff: DIFF_CONTROLLER
      },
      {
        path: 'helloai-core/src/main/java/com/helloai/core/agent/runtime/git/AcceptanceVerifier.java',
        changeType: 'M',
        additions: 24,
        deletions: 6,
        diff: DIFF_VERIFIER
      },
      {
        path: 'helloai-ui/src/views/task/components/TaskGitDeliveryPanel.vue',
        changeType: 'A',
        additions: 312,
        deletions: 0,
        diff: DIFF_PANEL
      },
      {
        path: 'helloai-ui/src/api/gitDelivery.ts',
        changeType: 'A',
        additions: 48,
        deletions: 0
      },
      {
        path: 'helloai-ui/src/components/OldDeliveryCard.vue',
        changeType: 'D',
        additions: 0,
        deletions: 120
      },
      {
        path: 'doc/design/adr/ADR-021-git-交付闸门与回退语义.md',
        changeType: 'A',
        additions: 64,
        deletions: 0
      }
    ],
    commits: [
      {
        sha: '8f3c2a1d5e7b90',
        subTaskId: 12,
        author: 'executor:claude-code',
        subject: 'feat(git): 交付面板四区骨架与只读数据装配',
        at: '2026-12-13T11:42:07+08:00'
      },
      {
        sha: 'd51b7e93a0c2f4',
        subTaskId: 13,
        author: 'executor:trae',
        subject: 'fix(git): 超时退出码归环境不可用，不算验收失败',
        at: '2026-12-13T11:20:35+08:00'
      },
      {
        sha: '3c9af820d741eb',
        subTaskId: 14,
        author: 'executor:builtin',
        subject: 'test(git): 补验收三态与 sha 绑定用例',
        at: '2026-12-13T10:58:12+08:00'
      }
    ]
  },
  acceptance: {
    kind: 'AUTOMATED',
    command: 'mvn -q -pl helloai-core -am test -Dtest=AcceptanceVerifierTest -DskipTests=false',
    status: 'PASSED',
    exitCode: 0,
    durationMs: 41208,
    environment: 'sandbox:helloai-nogit-jdk17 / maven 3.9.15',
    executedAt: '2026-12-13T11:43:30+08:00',
    verifiedSha: '8f3c2a1d5e7b904c6a2f18d3b5e70c4a9d1f6b28',
    publishedSha: '8f3c2a1d5e7b904c6a2f18d3b5e70c4a9d1f6b28',
    consistency: 'MATCH',
    outputSummary: '[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0\n[INFO] BUILD SUCCESS',
    reviewer: {
      verdict: 'APPROVED',
      agentName: 'reviewer:qwen-max',
      at: '2026-12-13T11:47:02+08:00',
      comment: '四区字段与设计一致；diff 未落库，符合「不造第二事实源」。'
    }
  },
  checkoutCommand: 'git fetch origin helloai/t1024 && git checkout -b review/t1024 FETCH_HEAD',
  actions: { canApprove: true, canReject: true, canRerun: true, blockedReason: null },
  warnings: []
}

const MOCK_NOT_DECLARED: GitDelivery = {
  taskId: 1023,
  taskTitle: '重构质量看板聚合口径',
  state: 'DELIVERY_BLOCKED',
  required: true,
  workspace: {
    projectName: 'HelloAI 平台主仓',
    repoUrl: 'https://gitee.com/yhzx/helloai.git',
    projectId: 3,
    workspaceId: 7,
    workspacePath: '/data/helloai/workspaces/workspace-7/repo',
    baseBranch: 'helloai/main',
    branch: 'helloai/t1023',
    headSha: 'c02e7b814f3a9d65b7e21c04a8f3d9e5b61702ca',
    headSubject: 'refactor(quality): 看板聚合改按子任务口径',
    headAt: '2026-12-13T09:15:44+08:00',
    leaseOwner: 'task:1023',
    queuePosition: 2,
    queueTotal: 3
  },
  changes: {
    baseSha: '4b7e9d0f2c8a6315e9d47b20f1c8a3d5e6b7410c',
    mergedSha: 'c02e7b814f3a9d65b7e21c04a8f3d9e5b61702ca',
    commitCount: 1,
    files: [
      {
        path: 'helloai-core/src/main/java/com/helloai/core/quality/service/impl/QualityDashboardServiceImpl.java',
        changeType: 'M',
        additions: 57,
        deletions: 31,
        diff: [
          '@@ -88,7 +88,11 @@ public class QualityDashboardServiceImpl {',
          '     public DashboardSummary summarize(Long taskId) {',
          '-        return aggregate(reviewRepository.findByTask(taskId));',
          '+        // 口径改为「按子任务」：同一子任务多次 attempt 只算最后一次',
          '+        var latest = reviewRepository.findLatestPerSubTask(taskId);',
          '+        return aggregate(latest);',
          '     }'
        ].join('\n')
      },
      {
        path: 'helloai-start/src/main/resources/db/migration/V158__quality_dashboard_index.sql',
        changeType: 'A',
        additions: 12,
        deletions: 0
      }
    ],
    commits: [
      {
        sha: 'c02e7b814f3a',
        subTaskId: 21,
        author: 'executor:codex-cli',
        subject: 'refactor(quality): 看板聚合改按子任务口径',
        at: '2026-12-13T09:15:44+08:00'
      }
    ]
  },
  acceptance: {
    kind: 'AUTOMATED',
    command: null,
    status: 'NOT_DECLARED',
    exitCode: null,
    durationMs: null,
    environment: 'sandbox:helloai-nogit-jdk17 / maven 3.9.15',
    executedAt: null,
    verifiedSha: null,
    publishedSha: null,
    consistency: 'NOT_VERIFIED',
    outputSummary: null,
    reviewer: {
      verdict: 'APPROVED',
      agentName: 'reviewer:qwen-max',
      at: '2026-12-13T09:41:10+08:00',
      comment: '代码逻辑正确，但没给验收命令，无法判断回归。'
    }
  },
  checkoutCommand: 'git fetch origin helloai/t1023 && git checkout -b review/t1023 FETCH_HEAD',
  actions: {
    canApprove: false,
    canReject: true,
    canRerun: false,
    blockedReason: '验收类型为 AUTOMATED 但未声明命令，按发布闸门判据不可发布'
  },
  warnings: [
    '该子任务带 Git 派发载荷（代码任务），却未声明验收命令 —— 「没写测试」不等于「测试通过」，因此停在交付前。',
    '审核已通过（APPROVED），但审核意见不能替代机器验收：本面板的「验收」区为空。'
  ]
}

const MOCK_FAILED: GitDelivery = {
  taskId: 1022,
  taskTitle: '修验收超时退出码误判',
  state: 'DELIVERY_BLOCKED',
  required: true,
  workspace: {
    projectName: 'HelloAI 平台主仓',
    repoUrl: 'https://gitee.com/yhzx/helloai.git',
    projectId: 3,
    workspaceId: 7,
    workspacePath: '/data/helloai/workspaces/workspace-7/repo',
    baseBranch: 'helloai/main',
    branch: 'helloai/t1022',
    headSha: '4d18c9a07b3e52f6a8d104c7e9b50a3f2c8d61b7',
    headSubject: 'fix(git): 超时退出码按环境不可用处理',
    headAt: '2026-12-12T20:31:55+08:00',
    leaseOwner: null,
    queuePosition: null,
    queueTotal: 3
  },
  changes: {
    baseSha: '4b7e9d0f2c8a6315e9d47b20f1c8a3d5e6b7410c',
    mergedSha: '7a2f5c8d1e90b346c5d78a02f4b6e1938c0d5a47',
    commitCount: 2,
    files: [
      {
        path: 'helloai-core/src/main/java/com/helloai/core/agent/runtime/git/AcceptanceVerifier.java',
        changeType: 'M',
        additions: 18,
        deletions: 4,
        diff: DIFF_VERIFIER
      },
      {
        path: 'helloai-core/src/test/java/com/helloai/core/agent/runtime/git/AcceptanceVerifierTest.java',
        changeType: 'M',
        additions: 42,
        deletions: 3
      }
    ],
    commits: [
      {
        sha: '7a2f5c8d1e90',
        subTaskId: 18,
        author: 'executor:builtin',
        subject: 'fix(git): 超时退出码按环境不可用处理',
        at: '2026-12-12T20:31:55+08:00'
      }
    ]
  },
  acceptance: {
    kind: 'AUTOMATED',
    command: 'mvn -q -pl helloai-core -am test -Dtest=AcceptanceVerifierTest -DskipTests=false',
    status: 'FAILED',
    exitCode: 1,
    durationMs: 41208,
    environment: 'sandbox:helloai-nogit-jdk17 / maven 3.9.15',
    executedAt: '2026-12-12T20:33:41+08:00',
    verifiedSha: '7a2f5c8d1e90b346c5d78a02f4b6e1938c0d5a47',
    publishedSha: null,
    consistency: 'NOT_PUBLISHED',
    outputSummary: FAIL_OUTPUT,
    reviewer: {
      verdict: 'PENDING',
      agentName: '—',
      at: null,
      comment: null
    }
  },
  checkoutCommand: 'git fetch origin helloai/t1022 && git checkout -b review/t1022 FETCH_HEAD',
  actions: {
    canApprove: false,
    canReject: true,
    canRerun: true,
    blockedReason: '验收未通过，任务分支已回退到合并前提交，等待返工'
  },
  warnings: [
    '验收失败（exitCode=1），未发布；任务分支已回退到合并前 sha（rolledBackFrom=7a2f5c8d1e90）。',
    '分支内容 = 已验收内容：回退是为了避免未通过验收的提交被后续子任务一起发布。'
  ]
}

/** 演示用场景清单（预览页的任务切换器用） */
export const MOCK_SCENES: Array<{ taskId: number; label: string; state: string }> = [
  { taskId: 1024, label: '#1024 可交付', state: 'READY_FOR_HUMAN' },
  { taskId: 1023, label: '#1023 缺验收命令', state: 'DELIVERY_BLOCKED' },
  { taskId: 1022, label: '#1022 验收失败已回退', state: 'DELIVERY_BLOCKED' }
]

const MOCKS: Record<number, GitDelivery> = {
  1024: MOCK_READY,
  1023: MOCK_NOT_DECLARED,
  1022: MOCK_FAILED
}

function mockFor(taskId: number): GitDelivery {
  const base = MOCKS[taskId] ?? MOCK_READY
  // 深拷贝：面板内会改写（如切换选中文件），不要让 mock 单例被演示污染
  return JSON.parse(JSON.stringify(base)) as GitDelivery
}

export const gitDeliveryApi = {
  /**
   * 取某个任务的 Git 交付数据。
   *
   * TODO(P1)：后端端点就绪后替换为
   *   return request.get(`/task/${taskId}/git-delivery`)
   * 现在返回 mock，只为本页面骨架可预览。
   */
  async getByTask(taskId: number): Promise<GitDelivery> {
    await new Promise((resolve) => setTimeout(resolve, MOCK_LATENCY))
    return mockFor(taskId)
  }
}
