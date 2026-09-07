package com.sqlmanager.engine.migration;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * v3.27：可动态调整许可数的信号量。
 * 
 * 继承 Semaphore 以访问 protected 的 reducePermits 方法，
 * 支持运行时动态增减并发许可数，用于自适应源库读并发控制。
 * 
 * 参考：Java Semaphore 的 permit 数在构造后无法直接修改，
 * 通过 release() 增加许可，reducePermits() 减少许可。
 */
public class AdjustableSemaphore extends Semaphore {

    /** 当前最大许可数（逻辑上限，实际许可数可能因未归还而暂时过剩） */
    private final AtomicInteger maxPermits;

    /**
     * @param permits 初始许可数
     */
    public AdjustableSemaphore(int permits) {
        super(permits);
        this.maxPermits = new AtomicInteger(permits);
    }

    /**
     * @param permits 初始许可数
     * @param fair 是否公平模式
     */
    public AdjustableSemaphore(int permits, boolean fair) {
        super(permits, fair);
        this.maxPermits = new AtomicInteger(permits);
    }

    /**
     * 动态调整最大许可数。
     * - 增加许可：release(diff) 追加额外许可
     * - 减少许可：reducePermits(diff) 回收许可
     * 注意：当前已借出的许可不受影响，减少的是空闲许可数。
     *
     * @param newMax 新的最大许可数（必须 >= 1）
     */
    public void setMaxPermits(int newMax) {
        if (newMax < 1) {
            throw new IllegalArgumentException("maxPermits must be >= 1, got " + newMax);
        }
        int oldMax = maxPermits.getAndSet(newMax);
        int diff = newMax - oldMax;
        if (diff > 0) {
            // 增加许可：释放额外许可到池中
            release(diff);
        } else if (diff < 0) {
            // 减少许可：回收空闲许可
            reducePermits(-diff);
        }
    }

    /** 获取当前最大许可数 */
    public int getMaxPermits() {
        return maxPermits.get();
    }
}