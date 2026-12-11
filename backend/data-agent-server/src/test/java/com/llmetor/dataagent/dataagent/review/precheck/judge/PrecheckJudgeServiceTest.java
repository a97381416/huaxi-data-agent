package com.llmetor.dataagent.dataagent.review.precheck.judge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.review.precheck.support.StubPrecheckComponents.QueueChatModel;
import com.llmetor.dataagent.dataagent.review.rule.EntryRulePlan;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 预审 LLM 裁判服务单测（对齐文档 04：TC-704 脏 JSON 三级兜底 + TC-705 全局并发信号量隔离）。
 */
class PrecheckJudgeServiceTest {

    private static EntryRulePlan plan(long entryId) {
        return new EntryRulePlan(entryId, "DOC_FEASIBILITY", "可研批复", 0,
                EntryRulePlan.MATCH_L3_GENERIC, null, List.of("G1"), "CONDITIONAL", null, List.of());
    }

    private static PrecheckJudgeService.JudgeInput input(long entryId) {
        return new PrecheckJudgeService.JudgeInput(null, plan(entryId), "摘要",
                "[第1页]\n川发改基础〔2026〕418号", "未触发视觉分支", null, List.of());
    }

    // ────────────────────────── TC-704 ──────────────────────────

    @Test
    @DisplayName("TC-704A：Markdown 围栏 + 尾逗号轻度脏 JSON → JsonRepair 修复后正常落结论")
    void dirtyJsonWithFencesIsRepaired() {
        String dirty = "```json\n{\"light_color\":\"GREEN\",\"suggest_action\":\"APPROVE\","
                + "\"evidence_summary\":\"[第1页] 一致\",\"prefill_pm_opinion\":\"同意。\",}\n```";
        PrecheckJudgeService service = new PrecheckJudgeService(new QueueChatModel(dirty),
                new Semaphore(6), new ObjectMapper());

        PrecheckJudgeService.Judgement judgement = service.judge(input(1));

        assertThat(judgement.degraded()).isFalse();
        assertThat(judgement.lightColor()).isEqualTo("GREEN");
        assertThat(judgement.suggestAction()).isEqualTo("APPROVE");
        assertThat(judgement.evidenceSummary()).contains("第1页");
    }

    @Test
    @DisplayName("TC-704B：彻底不可解析乱码 → 重试 1 次后单条优雅降级 YELLOW/MANUAL_REVIEW")
    void totallyUnparsableDegradesGracefully() {
        QueueChatModel broken = new QueueChatModel("对不起，文件内...", "仍然是一段截断乱码");
        PrecheckJudgeService service = new PrecheckJudgeService(broken, new Semaphore(6), new ObjectMapper());

        PrecheckJudgeService.Judgement judgement = service.judge(input(2));

        assertThat(judgement.degraded()).isTrue();
        assertThat(judgement.lightColor()).isEqualTo("YELLOW");
        assertThat(judgement.suggestAction()).isEqualTo("MANUAL_REVIEW");
        assertThat(judgement.degradedReason()).isEqualTo("LLM_JSON_INVALID");
        assertThat(broken.callCount.get()).isEqualTo(2); // 首次 + 重试 1 次（反向断言：绝不无限重试）
    }

    @Test
    @DisplayName("TC-704C：非法枚举 light_color=BLUE 两次 → 视为解析失败重试后仍降级，绝不写脏枚举")
    void invalidEnumNeverPersists() {
        String blueJson = "{\"light_color\":\"BLUE\",\"suggest_action\":\"APPROVE\","
                + "\"evidence_summary\":\"x\",\"prefill_pm_opinion\":\"y\"}";
        QueueChatModel blue = new QueueChatModel(blueJson, blueJson); // 两次都非法 → 重试后仍降级
        PrecheckJudgeService service = new PrecheckJudgeService(blue, new Semaphore(6), new ObjectMapper());

        PrecheckJudgeService.Judgement judgement = service.judge(input(3));

        assertThat(judgement.degraded()).isTrue();
        assertThat(List.of("GREEN", "YELLOW", "RED")).contains(judgement.lightColor());
        assertThat(judgement.lightColor()).isEqualTo("YELLOW"); // 降级固定黄灯
    }

    @Test
    @DisplayName("TC-704D：模型调用抛异常 → 重试后降级，不抛未捕获异常")
    void modelExceptionDegradesNotThrows() {
        QueueChatModel failing = new QueueChatModel();
        failing.failureToThrow = new RuntimeException("connection reset");
        PrecheckJudgeService service = new PrecheckJudgeService(failing, new Semaphore(6), new ObjectMapper());

        PrecheckJudgeService.Judgement judgement = service.judge(input(4));

        assertThat(judgement.degraded()).isTrue();
        assertThat(judgement.degradedReason()).isEqualTo("LLM_ERROR");
        assertThat(failing.callCount.get()).isEqualTo(2);
    }

    // ────────────────────────── TC-705 ──────────────────────────

    @Test
    @DisplayName("TC-705：15 并发裁判请求 → 全局信号量死卡峰值 ≤6，结束后许可全额归还无泄漏")
    void globalSemaphoreCapsConcurrentLlmCalls() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        QueueChatModel slow = new QueueChatModel() {
            @Override
            public org.springframework.ai.chat.model.ChatResponse call(
                    org.springframework.ai.chat.prompt.Prompt prompt) {
                int now = inFlight.incrementAndGet();
                maxInFlight.accumulateAndGet(now, Math::max);
                try {
                    Thread.sleep(120);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                inFlight.decrementAndGet();
                return super.call(prompt);
            }
        };
        Semaphore semaphore = new Semaphore(6);
        PrecheckJudgeService service = new PrecheckJudgeService(slow, semaphore, new ObjectMapper());

        int threads = 15;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        java.util.List<Future<PrecheckJudgeService.Judgement>> futures = new java.util.ArrayList<>();
        for (long i = 1; i <= threads; i++) {
            final long idx = i;
            futures.add(pool.submit(() -> {
                start.await();
                return service.judge(input(idx));
            }));
        }
        start.countDown();
        for (Future<PrecheckJudgeService.Judgement> f : futures) {
            assertThat(f.get().lightColor()).isEqualTo("GREEN");
        }
        pool.shutdownNow();

        assertThat(maxInFlight.get()).isLessThanOrEqualTo(6); // 物理隔离上限
        assertThat(semaphore.availablePermits()).isEqualTo(6); // 无信号量泄漏
    }
}
