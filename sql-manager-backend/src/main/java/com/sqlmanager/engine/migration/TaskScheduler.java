package com.sqlmanager.engine.migration;

import com.sqlmanager.common.exception.BusinessException;
import com.sqlmanager.common.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.concurrent.*;

/**
 * 任务调度器（并发控制）
 *
 * 设计决策（参考腾讯云 DTS + 金仓 KDT 的任务调度策略）：
 *
 * 1. 并发控制：
 *    - 使用 Semaphore 控制同时运行的任务数（默认 max_concurrent_tasks=3）
 *    - 超过限制的任务进入等待队列，有空闲槽位时自动执行
 *
 * 2. 线程池管理：
 *    - 固定大小线程池（核心线程数 = max_concurrent_tasks）
 *    - 每个迁移任务在独立线程中执行，互不干扰
 *
 * 3. 任务生命周期：
 *    - submit() → 提交任务，获取 Future
 *    - cancel() → 中断任务（设置 cancelled 标志 + 关闭连接）
 *    - registerContext() → 注册运行上下文（供进度查询使用）
 *    - unregisterContext() → 注销上下文
 *
 * 4. 外键拓扑排序（后续实现）：
 *    - 启动项目时，根据表间外键关系确定任务执行顺序
 *    - 父表先于子表迁移，避免外键约束冲突
 */
@Slf4j
public class TaskScheduler {

    /** 并发控制信号量（许可数 = max_concurrent_tasks） */
    private volatile Semaphore concurrencyLimiter;

    /** 任务执行线程池 */
    private ExecutorService executorService;

    /** 运行中的任务：key = taskId, value = Future */
    private final Map<Long, Future<?>> runningTasks = new ConcurrentHashMap<>();

    /** 运行中的迁移上下文：key = taskId, value = MigrationContext（供进度查询和取消操作使用） */
    private final Map<Long, MigrationContext> runningContexts = new ConcurrentHashMap<>();

    /** 当前最大并发数 */
    private volatile int maxConcurrent = 3;

    /**
     * 初始化/重新配置调度器
     *
     * @param maxConcurrentTasks 最大并发任务数
     */
    public synchronized void configure(int maxConcurrentTasks) {
        if (executorService != null) {
            executorService.shutdown();
        }
        this.maxConcurrent = maxConcurrentTasks;
        this.concurrencyLimiter = new Semaphore(maxConcurrentTasks);
        this.executorService = new ThreadPoolExecutor(
                maxConcurrentTasks,
                maxConcurrentTasks,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(100),
                new ThreadFactory() {
                    private int count = 0;
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "migration-worker-" + count++);
                        t.setDaemon(true);
                        return t;
                    }
                }
        );
        log.info("任务调度器已配置: maxConcurrent={}", maxConcurrentTasks);
    }

    /**
     * 提交迁移任务
     *
     * @param taskId   任务 ID
     * @param task     要执行的任务
     * @return Future 对象
     */
    public Future<?> submit(Long taskId, Runnable task) {
        // 确保调度器已初始化
        if (executorService == null) {
            configure(maxConcurrent);
        }

        // 尝试获取并发许可
        if (!concurrencyLimiter.tryAcquire()) {
            throw new BusinessException(ErrorCode.CONCURRENCY_LIMIT);
        }

        Future<?> future = executorService.submit(() -> {
            try {
                task.run();
            } catch (Exception e) {
                log.error("迁移任务执行异常: taskId={}", taskId, e);
            } finally {
                runningTasks.remove(taskId);
                runningContexts.remove(taskId);
                concurrencyLimiter.release();
            }
        });

        runningTasks.put(taskId, future);
        log.info("迁移任务已提交: taskId={}, 当前运行中: {}/{}", taskId, runningTasks.size(), maxConcurrent);
        return future;
    }

    /**
     * 注册运行中的迁移上下文（在 worker 线程构建完上下文后调用）
     * 注册后，进度查询和取消操作才能获取到该上下文
     */
    public void registerContext(Long taskId, MigrationContext context) {
        runningContexts.put(taskId, context);
        log.debug("迁移上下文已注册: taskId={}", taskId);
    }

    /**
     * 注销运行中的迁移上下文（任务完成/失败/取消后调用）
     */
    public void unregisterContext(Long taskId) {
        runningContexts.remove(taskId);
        log.debug("迁移上下文已注销: taskId={}", taskId);
    }

    /**
     * 取消任务
     */
    public boolean cancel(Long taskId) {
        // 设置取消标志（MigrationExecutor 循环中检查此标志）
        MigrationContext context = runningContexts.get(taskId);
        if (context != null) {
            context.setCancelled(true);
        }

        // 取消 Future
        Future<?> future = runningTasks.get(taskId);
        if (future != null) {
            boolean cancelled = future.cancel(true);
            runningTasks.remove(taskId);
            runningContexts.remove(taskId);
            concurrencyLimiter.release();
            log.info("迁移任务已取消: taskId={}, result={}", taskId, cancelled);
            return cancelled;
        }
        return false;
    }

    /**
     * 获取当前运行中的任务数
     */
    public int getRunningCount() {
        return runningTasks.size();
    }

    /**
     * 获取指定任务的迁移上下文（用于查询实时进度）
     */
    public MigrationContext getRunningContext(Long taskId) {
        return runningContexts.get(taskId);
    }

    /**
     * 检查任务是否正在运行
     */
    public boolean isRunning(Long taskId) {
        return runningTasks.containsKey(taskId);
    }
}
