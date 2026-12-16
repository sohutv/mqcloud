package com.sohu.tv.mq.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;

/**
 * 委托ScheduledExecutorService
 */
public class DelegateScheduledExecutor extends AbstractExecutorService implements ScheduledExecutorService {

    public Logger logger = LoggerFactory.getLogger(getClass());

    private ScheduledExecutorService scheduledExecutorService;

    private List<ScheduledFuture> scheduledFutureList;

    private String threadNamePrefix;

    private String clientName;

    private volatile boolean shutdown;

    public DelegateScheduledExecutor(ScheduledExecutorService scheduledExecutorService, String threadNamePrefix, String clientName) {
        this.scheduledExecutorService = scheduledExecutorService;
        this.scheduledFutureList = new ArrayList<>();
        this.threadNamePrefix = threadNamePrefix;
        this.clientName = clientName;
    }

    @Override
    public void shutdown() {
        if (shutdown) {
            return;
        }
        logger.info("{}:{} cancel scheduled future list size: {}", clientName, threadNamePrefix, scheduledFutureList.size());
        for (ScheduledFuture scheduledFuture : scheduledFutureList) {
            scheduledFuture.cancel(true);
        }
        scheduledFutureList.clear();
        shutdown = true;
    }

    @Override
    public List<Runnable> shutdownNow() {
        shutdown();
        return Collections.EMPTY_LIST;
    }

    @Override
    public boolean isShutdown() {
        return shutdown;
    }

    @Override
    public boolean isTerminated() {
        return shutdown;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return shutdown;
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        checkShutdown();
        return scheduledExecutorService.schedule(command, delay, unit);
    }


    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
        checkShutdown();
        return scheduledExecutorService.schedule(callable, delay, unit);
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
        checkShutdown();
        ScheduledFuture scheduledFuture = scheduledExecutorService.scheduleAtFixedRate(command, initialDelay, period, unit);
        scheduledFutureList.add(scheduledFuture);
        return scheduledFuture;
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
        checkShutdown();
        ScheduledFuture scheduledFuture = scheduledExecutorService.scheduleWithFixedDelay(command, initialDelay, delay, unit);
        scheduledFutureList.add(scheduledFuture);
        return scheduledFuture;
    }

    @Override
    public void execute(Runnable command) {
        checkShutdown();
        scheduledExecutorService.execute(command);
    }

    private void checkShutdown() {
        if (shutdown) {
            throw new RejectedExecutionException(clientName + ":" + threadNamePrefix + " already shutdown");
        }
    }
}
