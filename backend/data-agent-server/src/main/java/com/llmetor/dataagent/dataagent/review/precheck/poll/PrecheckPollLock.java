package com.llmetor.dataagent.dataagent.review.precheck.poll;

/**
 * 轮询防重锁（多实例部署时保证同一时刻只有一个实例在扫库）。
 */
public interface PrecheckPollLock {

    /** 尝试获取本轮轮询锁；拿不到直接跳过本轮，不阻塞不等待 */
    boolean tryAcquire();
}
