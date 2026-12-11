package com.llmetor.dataagent.dataagent.review.precheck.queue;

import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TC-1.5：多 Worker 并发抢占互斥（SKIP LOCKED + CAS，仅 1 个成功）+ 租约过期自动回收重排 + 退避重排。
 */
class PrecheckJobStoreConcurrencyTest {

    private JdbcTemplate jdbc;
    private PrecheckJobStore store;

    @BeforeEach
    void setUp() {
        DataSource ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        store = new PrecheckJobStore(ds);
    }

    private void insertQueuedJob(String ledgerId, int priority) {
        jdbc.update("INSERT INTO agentx_review_precheck_job (task_id, ledger_id, instance_id, trigger_type, "
                        + "priority, ledger_fingerprint, rule_bundle_hash, status, total_entries) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)",
                "9000" + ledgerId, ledgerId, "9100" + ledgerId, "SUBMIT", priority,
                "fp-" + ledgerId, "hash-" + ledgerId, "QUEUED", 1);
    }

    @Test
    @DisplayName("TC-1.5a：4 个 Worker 线程并发抢占同一条 QUEUED Job → 仅 1 个抢占成功，其余 empty")
    void concurrentClaimExactlyOneWinner() throws Exception {
        insertQueuedJob("21", 50);
        int workers = 4;
        CyclicBarrier startLine = new CyclicBarrier(workers);
        CountDownLatch done = new CountDownLatch(workers);
        AtomicInteger winners = new AtomicInteger();
        List<String> winnerIds = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        for (int i = 0; i < workers; i++) {
            final String workerId = "race-worker-" + i;
            Thread t = new Thread(() -> {
                try {
                    startLine.await();
                    Optional<PrecheckJob> claimed = store.claimNext(workerId, 300, LocalDateTime.now());
                    if (claimed.isPresent()) {
                        winners.incrementAndGet();
                        winnerIds.add(claimed.get().getWorkerId());
                    }
                } catch (Exception e) {
                    // 计数为 0 的失败路径由断言暴露
                } finally {
                    done.countDown();
                }
            });
            t.start();
        }
        done.await();

        assertThat(winners.get()).isEqualTo(1);                 // 反向禁止项：绝不多实例并发消费同一 Job
        String owner = jdbc.queryForObject(
                "SELECT worker_id FROM agentx_review_precheck_job WHERE ledger_id = '21'", String.class);
        assertThat(owner).isEqualTo(winnerIds.get(0));          // 状态归属与赢家一致
        assertThat(owner).startsWith("race-worker-");
    }

    @Test
    @DisplayName("TC-1.5b：构造 lease_until 过期 1 分钟的 RUNNING Job → 回收重排回 QUEUED；未过期的不回收")
    void expiredLeaseReclaimedOnly() {
        insertQueuedJob("31", 50);
        LocalDateTime now = LocalDateTime.now();

        // Worker A 正常抢单（租约 300s 未过期）
        assertThat(store.claimNext("worker-a", 300, now)).isPresent();
        // Worker B 抢下一条（制造过期租约：直接把 A 单租约拨回 1 分钟前）
        jdbc.update("UPDATE agentx_review_precheck_job SET lease_until = ? WHERE ledger_id = '31'",
                now.minusMinutes(1));

        int reclaimed = store.reclaimExpiredLeases(now);

        assertThat(reclaimed).isEqualTo(1);
        assertThat(store.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
        String workerId = jdbc.queryForObject(
                "SELECT worker_id FROM agentx_review_precheck_job WHERE ledger_id = '31'", String.class);
        assertThat(workerId).isNull(); // 僵死 Worker 标记已清空
        // 回收后可被新 Worker 正常重抢
        assertThat(store.claimNext("worker-c", 300, now)).isPresent();
    }

    @Test
    @DisplayName("TC-1.5c：优先级插队（P1 重提 100 先于常规 50 被抢）+ FAILED 指数退避重排")
    void priorityOrderAndRetryBackoff() {
        insertQueuedJob("41", 50);
        insertQueuedJob("42", 100); // P1 重提插队

        Optional<PrecheckJob> first = store.claimNext("w1", 300, LocalDateTime.now());
        assertThat(first).isPresent();
        assertThat(first.get().getLedgerId()).isEqualTo("42"); // 优先级高者先出

        // 非本单 owner（错误 worker_id）失败上报不生效
        LocalDateTime now = LocalDateTime.now();
        assertThat(store.markFailed(999999L, "w-wrong", "boom", 3, 60, now)).isFalse();
        // 41 号执行失败：重试 1 次 → 退避 120s（base 60 * 2^1）
        Optional<PrecheckJob> second = store.claimNext("w2", 300, now);
        assertThat(second).isPresent();
        assertThat(second.get().getLedgerId()).isEqualTo("41");
        assertThat(store.markFailed(second.get().getId(), "w2", "boom", 3, 60, now)).isTrue();
        assertThat(store.countByStatus(PrecheckJob.STATUS_FAILED)).isEqualTo(1);

        // 退避未到 → 不重排
        store.requeueRetryable(3, now.plusSeconds(10));
        assertThat(store.countByStatus(PrecheckJob.STATUS_QUEUED)).isZero();
        // 退避到期 → 重排回 QUEUED
        store.requeueRetryable(3, now.plusSeconds(121));
        assertThat(store.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
    }
}
