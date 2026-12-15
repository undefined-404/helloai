package com.helloai.core.agent.runtime.git;

/**
 * 四值交付闸门（`GT-15` / `B4-2` / Q4）：候选验收后，发布前后断言
 * {@code verified == reviewed == published == candidate}。
 *
 * <p>文档档（验收 {@code NOT_APPLICABLE}）跳过 {@code verified} 断言，其余三值仍必须等值。</p>
 */
public final class DeliveryShaGate {

    private DeliveryShaGate() {
    }

    public enum BlockReason {
        CANDIDATE_SHA_MISSING,
        CANDIDATE_TIP_MISMATCH,
        VERIFIED_SHA_MISSING,
        VERIFIED_SHA_MISMATCH,
        REVIEWED_SHA_MISSING,
        REVIEWED_SHA_MISMATCH,
        PUBLISHED_SHA_MISSING,
        PUBLISHED_SHA_MISMATCH,
        TIP_UNREADABLE
    }

    public record Decision(boolean publishable, BlockReason blockReason, String message) {
        static Decision allow() {
            return new Decision(true, null, "四值交付断言通过");
        }

        static Decision block(BlockReason reason, String message) {
            return new Decision(false, reason, message);
        }
    }

    /** 候选 / 验收结论是否就绪：文档档 NOT_APPLICABLE 允许 verifiedSha 为空。 */
    public static boolean candidateReady(String candidateSha, String verifiedSha,
                                         String acceptanceStatus) {
        if (isBlank(candidateSha)) {
            return false;
        }
        if (candidateSha.equals(verifiedSha)) {
            return true;
        }
        return "NOT_APPLICABLE".equals(acceptanceStatus) && isBlank(verifiedSha);
    }

    /** 发布前闸门：候选 = 任务分支 tip = verified = reviewed。 */
    public static Decision judgeBeforePublish(String candidateSha, String verifiedSha,
                                               String reviewedSha, String tipSha,
                                               boolean verifiedShaRequired) {
        return judgeInternal(candidateSha, verifiedSha, reviewedSha, null, tipSha,
                verifiedShaRequired, false);
    }

    /** 发布后闸门：五值等值（doc 档跳过 verified）。 */
    public static Decision judge(String candidateSha, String verifiedSha,
                                 String reviewedSha, String publishedSha,
                                 String tipSha, boolean verifiedShaRequired) {
        return judgeInternal(candidateSha, verifiedSha, reviewedSha, publishedSha, tipSha,
                verifiedShaRequired, true);
    }

    private static Decision judgeInternal(String candidateSha, String verifiedSha,
                                          String reviewedSha, String publishedSha,
                                          String tipSha, boolean verifiedShaRequired,
                                          boolean requirePublished) {
        if (isBlank(candidateSha)) {
            return Decision.block(BlockReason.CANDIDATE_SHA_MISSING,
                    "缺少候选提交 candidateSha，无法证明交付对象；按 fail-close 拒绝发布");
        }
        if (isBlank(tipSha)) {
            return Decision.block(BlockReason.TIP_UNREADABLE,
                    "读取任务分支 tip 失败，无法确认待发布提交；按 fail-close 拒绝发布");
        }
        if (!candidateSha.equals(tipSha)) {
            return Decision.block(BlockReason.CANDIDATE_TIP_MISMATCH,
                    "候选提交 " + candidateSha + " 与任务分支 tip " + tipSha + " 不一致，本次不发布");
        }
        if (isBlank(verifiedSha)) {
            if (verifiedShaRequired) {
                return Decision.block(BlockReason.VERIFIED_SHA_MISSING,
                        "验收结论为 PASSED 但未携带 verifiedSha，无法证明发布内容就是验收过的版本；"
                                + "按 fail-close 拒绝发布");
            }
        } else if (!verifiedSha.equals(candidateSha)) {
            return Decision.block(BlockReason.VERIFIED_SHA_MISMATCH,
                    "验收对应的提交 " + verifiedSha + " 与候选提交 " + candidateSha + " 不一致，本次不发布");
        }
        if (isBlank(reviewedSha)) {
            return Decision.block(BlockReason.REVIEWED_SHA_MISSING,
                    "缺少审核对象 reviewedSha，无法证明发布内容经过审核；按 fail-close 拒绝发布");
        }
        if (!reviewedSha.equals(candidateSha)) {
            return Decision.block(BlockReason.REVIEWED_SHA_MISMATCH,
                    "审核过的提交 " + reviewedSha + " 与候选提交 " + candidateSha + " 不一致，本次不发布");
        }
        if (requirePublished) {
            if (isBlank(publishedSha)) {
                return Decision.block(BlockReason.PUBLISHED_SHA_MISSING,
                        "发布后未读回远端任务分支 sha，无法证明已发布内容就是候选提交；按 fail-close 拒绝");
            }
            if (!publishedSha.equals(candidateSha)) {
                return Decision.block(BlockReason.PUBLISHED_SHA_MISMATCH,
                        "发布后读回的远端提交 " + publishedSha + " 与候选提交 " + candidateSha
                                + " 不一致，本次交付不成立");
            }
        }
        return Decision.allow();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
