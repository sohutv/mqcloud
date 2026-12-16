package com.sohu.tv.mq.util;

import org.apache.rocketmq.common.ThreadFactoryImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全局任务线程池
 */
public class GlobalExecutor {
    public static final Logger logger = LoggerFactory.getLogger(GlobalExecutor.class);
    private static ConcurrentMap<String, ExecutorService> scheduledExecutorMap = new ConcurrentHashMap<>();

    public static ExecutorService buildExecutor(String threadName) {
        int corePoolSize = Runtime.getRuntime().availableProcessors();
        int maximumPoolSize = corePoolSize;
        return buildExecutor(threadName, corePoolSize, maximumPoolSize);
    }

    public static ExecutorService buildExecutor(String threadName, int corePoolSize, int maximumPoolSize) {
        return scheduledExecutorMap.computeIfAbsent(threadName, k -> _buildExecutor(threadName, corePoolSize, maximumPoolSize));
    }

    private static ExecutorService _buildExecutor(String threadName, int corePoolSize, int maximumPoolSize) {
        logger.info("build executor threadName:{} corePoolSize:{} maximumPoolSize:{}", threadName, corePoolSize, maximumPoolSize);
        ThreadPoolExecutor consumeExecutor = new ThreadPoolExecutor(
                corePoolSize,
                maximumPoolSize,
                1000 * 60,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(),
                new ThreadFactoryImpl(threadName + "-", true));
        return consumeExecutor;
    }

    public static ScheduledExecutorService buildMsgReConsumeExecutorService(String clientName) {
        return buildScheduledExecutor("GlobalMsgReConsume", clientName);
    }

    public static ScheduledExecutorService buildCleanExpireMsgExecutorService(String clientName) {
        return buildScheduledExecutor("GlobalCleanExpireMsg", clientName);
    }

    public static ScheduledExecutorService buildUpdateConsumerConfigExecutorService(String clientName) {
        return buildScheduledExecutor("GlobalUpdateConsumerConfig", clientName);
    }

    public static ScheduledExecutorService buildUpdateLmqConsumerRouteExecutorService(String clientName) {
        return buildScheduledExecutor("GlobalUpdateLmqConsumerRoute", clientName);
    }

    public static DelegateScheduledExecutor buildScheduledExecutor(String threadName, String clientName) {
        ExecutorService executorService = buildScheduledExecutor(threadName,
                Runtime.getRuntime().availableProcessors());
        return new DelegateScheduledExecutor((ScheduledExecutorService) executorService, threadName, clientName);
    }

    public static ExecutorService buildScheduledExecutor(String threadName, int threadNum) {
        return scheduledExecutorMap.computeIfAbsent(threadName, k -> _buildScheduledExecutor(threadName, threadNum));
    }

    private static ExecutorService _buildScheduledExecutor(String threadName, int threadNum) {
        logger.info("build scheduled executor threadName:{} threadNum:{}", threadName, threadNum);
        return Executors.newScheduledThreadPool(
                threadNum,
                new ThreadFactory() {
                    AtomicInteger idx = new AtomicInteger(0);

                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, threadName + "-" + idx.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });
    }
}
