package com.sohu.tv.mq.rocketmq;

import com.sohu.index.tv.mq.common.BatchConsumerCallback;
import com.sohu.index.tv.mq.common.ConsumerCallback;
import com.sohu.tv.mq.common.AbstractConfig;
import com.sohu.tv.mq.common.MQCloudClientException;
import com.sohu.tv.mq.dto.ConsumerConfigDTO;
import com.sohu.tv.mq.dto.DTOResult;
import com.sohu.tv.mq.metric.ConsumeStatManager;
import com.sohu.tv.mq.rocketmq.consumer.BatchMessageConsumer;
import com.sohu.tv.mq.rocketmq.consumer.IMessageConsumer;
import com.sohu.tv.mq.rocketmq.consumer.SingleMessageConsumer;
import com.sohu.tv.mq.rocketmq.consumer.deduplicate.DeduplicateSingleMessageConsumer;
import com.sohu.tv.mq.rocketmq.limiter.LeakyBucketRateLimiter;
import com.sohu.tv.mq.rocketmq.limiter.RateLimiter;
import com.sohu.tv.mq.rocketmq.limiter.SwitchableRateLimiter;
import com.sohu.tv.mq.rocketmq.limiter.TokenBucketRateLimiter;
import com.sohu.tv.mq.rocketmq.netty.SohuClientRemotingProcessor;
import com.sohu.tv.mq.rocketmq.redis.IRedis;
import com.sohu.tv.mq.route.AllocateMessageQueueByAffinity;
import com.sohu.tv.mq.util.Constant;
import com.sohu.tv.mq.util.GlobalExecutor;
import com.sohu.tv.mq.util.JSONUtil;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.*;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.impl.consumer.DefaultMQPushConsumerImpl;
import org.apache.rocketmq.client.impl.consumer.PullMessageService;
import org.apache.rocketmq.client.impl.factory.MQClientInstance;
import org.apache.rocketmq.client.trace.AsyncTraceDispatcher;
import org.apache.rocketmq.client.trace.hook.ConsumeMessageTraceHookImpl;
import org.apache.rocketmq.common.MixAll;
import org.apache.rocketmq.common.ServiceState;
import org.apache.rocketmq.common.ServiceThread;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.common.utils.HttpTinyClient;
import org.apache.rocketmq.common.utils.HttpTinyClient.HttpResult;
import org.apache.rocketmq.remoting.RPCHook;
import org.apache.rocketmq.remoting.RemotingClient;
import org.apache.rocketmq.remoting.protocol.RequestCode;
import org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel;

import java.lang.reflect.*;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;

import static org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel.CLUSTERING;

/**
 * rocketmq 消费者
 * 
 * @Description: push封装
 * @author copy from indexmq
 * @date 2018年1月17日
 */
@SuppressWarnings("deprecation")
public class RocketMQConsumer extends AbstractConfig {

    // 支持一批消息消费
    private BatchConsumerCallback<?, ?> batchConsumerCallback;

    /**
     * 消费者
     */
    protected DefaultMQPushConsumer consumer;

    @SuppressWarnings("rawtypes")
    private ConsumerCallback consumerCallback;

    /**
     * 是否重试
     */
    private boolean reconsume = true;

    /**
     * 是否debug
     */
    private boolean debug;

    // "tag1 || tag2 || tag3"
    private String subExpression = "*";

    private Set<String> tags;

    // 是否顺序消费
    private boolean consumeOrderly = false;

    // 跳过重试消息时间，默认为-1，即不跳过
    private volatile long retryMessageResetTo = -1;

    // 消息限速器
    private RateLimiter rateLimiter;

    private ScheduledExecutorService clientConfigScheduledExecutorService;

    private Class<?> consumerParameterTypeClass;

    // 是否开启统计
    private boolean enableStats = true;

    // 重试消息跳过的key
    private String retryMessageSkipKey;

    // 消费去重
    private boolean deduplicate;

    // 消费去重窗口时间，默认3分钟
    private int deduplicateWindowSeconds = 3 * 60 + 10;

    // 幂等消费用的redis
    private IRedis redis;

    // 消息消费
    private IMessageConsumer<?> messageConsumer;

    // 是否启动过了
    private boolean started;

    // 是否暂停消费
    private volatile boolean pause = false;

    // 消费方式: 0-集群消费 1-广播消费
    private int consumeWay;

    // 启动时是否重置队列的offset
    protected boolean resetOffsetWhenBoot;

    // 启动时重置队列的offset到某个时间戳
    public long resetOffsetTimestamp;

    // 启动时重置队列的offset到某个值
    private Map<MessageQueue, Long> resetQueueOffsetMap;

    private ScheduledExecutorService statsScheduledExecutorService;

    public RocketMQConsumer() {
    }

    /**
     * 一个应用创建一个Consumer，由应用来维护此对象，可以设置为全局对象或者单例<br>
     * ConsumerGroupName需要由应用来保证唯一
     */
    public RocketMQConsumer(String consumerGroup, String topic) {
        construct(consumerGroup, topic, false);
    }

    /**
     * 一个应用创建一个Consumer，由应用来维护此对象，可以设置为全局对象或者单例<br>
     * ConsumerGroupName需要由应用来保证唯一
     */
    public RocketMQConsumer(String consumerGroup, String topic, boolean useLeakyBucketRateLimiter) {
        construct(consumerGroup, topic, useLeakyBucketRateLimiter);
    }

    /**
     * 初始化
     */
    public RocketMQConsumer construct(String consumerGroup, String topic) {
        return construct(consumerGroup, topic, false);
    }

    /**
     * 初始化
     */
    public RocketMQConsumer construct(String consumerGroup, String topic, boolean useLeakyBucketRateLimiter) {
        setTopic(topic);
        setGroup(consumerGroup);
        consumer = new DefaultMQPushConsumer(consumerGroup);
        // 消费消息超时将会发回重试队列，超时时间由默认的15分钟修改为2小时
        consumer.setConsumeTimeout(2 * 60);
        // 初始化限速器
        if (useLeakyBucketRateLimiter) {
            initLeakyBucketRateLimiter();
        } else {
            initTokenBucketRateLimiter();
        }
        // 注册线程统计
        ConsumeStatManager.getInstance().register(getGroup());
        // 关闭最大等待时间
        getConsumer().setAwaitTerminationMillisWhenShutdown(10000);
        return this;
    }

    public synchronized boolean start() {
        return start(false);
    }

    private boolean start(boolean async) {
        if (started) {
            logger.info("topic:{} group:{} has started, do not start again!", getTopic(), group);
            return true;
        }
        try {
            // 初始化配置
            super.initConfig(consumer);
            // 初始化消费回调
            initConsumeCallback();
            // 初始化定时调度任务
            initScheduleTask();
            // 从某个时间点开始消费需要先暂停
            if (resetOffsetWhenBoot) {
                consumer.suspend();
            }
            // 消费者启动
            consumer.start();
            // init after start
            initAfterStart();
            started = true;
            logger.info("topic:{} group:{} start", getTopic(), group);
            return true;
        } catch (MQClientException e) {
            logger.error(e.getMessage(), e);
        } catch (MQCloudClientException e) {
            logger.error("init failed, turn to async init", e);
            if (!async) {
                asyncStart();
            }
        }
        return false;
    }

    /**
     * 异步启动
     */
    private void asyncStart() {
        new Thread(() -> {
            try {
                do {
                    logger.info("topic:{} group:{} is waiting async start", getTopic(), group);
                    Thread.sleep(5000);
                } while (!start(true));
            } catch (Throwable e) {
                logger.error("async start err", e);
            }
        }, "RocketMQConsumer-AsyncStart-" + getGroup()).start();
    }

    /**
     * 初始化消费回调
     */
    private void initConsumeCallback() throws MQClientException {
        if (getClusterInfoDTO().isBroadcast()) {
            consumer.setMessageModel(MessageModel.BROADCASTING);
        }
        // 订阅
        subscribe(topic);
        // 构建消费者对象
        messageConsumer = detectMessageConsumer();
        // 注册顺序或并发消费
        if (consumeOrderly) {
            consumer.registerMessageListener(new MessageListenerOrderly() {
                public ConsumeOrderlyStatus consumeMessage(List<MessageExt> msgs, ConsumeOrderlyContext context) {
                    return messageConsumer.consumeMessage(msgs, context);
                }
            });
        } else {
            consumer.registerMessageListener(new MessageListenerConcurrently() {
                public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> msgs,
                                                                ConsumeConcurrentlyContext context) {
                    return messageConsumer.consumeMessage(msgs, context);
                }
            });
        }
        // 初始化消费者参数类型
        initConsumerParameterTypeClass();
    }

    public void subscribe(String topic) throws MQClientException {
        if (topic == null) {
            return;
        }
        if (tags == null) {
            consumer.subscribe(topic, subExpression);
        } else {
            if (tags.size() == 1) {
                consumer.subscribe(topic, tags.iterator().next());
            } else {
                consumer.subscribe(topic, String.join("||", tags));
            }
        }
    }

    /**
     * 从mqcloud更新动态配置
     */
    public void initScheduleTask() {
        // 启动前先初始化一次，拉取到最新的配置
        initConsumerConfig(false);
        if (clientConfigScheduledExecutorService == null) {
            clientConfigScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    return new Thread(r, "updateConsumerConfigThread-" + getGroup());
                }
            });
        }
        clientConfigScheduledExecutorService.scheduleWithFixedDelay(this::initConsumerConfig, 5, 60, TimeUnit.SECONDS);
    }

    /**
     * 初始化消费者配置
     */
    public void initConsumerConfig() {
        initConsumerConfig(true);
    }

    /**
     * 初始化消费者配置
     */
    public void initConsumerConfig(boolean started) {
        try {
            String group = URLEncoder.encode(getGroup(), "UTF-8");
            HttpResult result = HttpTinyClient.httpGet(
                    "http://" + getMqCloudDomain() + "/consumer/config/" + group, null, null, "UTF-8",
                    5000);
            if (HttpURLConnection.HTTP_OK != result.code) {
                logger.error("http response err: code:{},info:{}", result.code, result.content);
                return;
            }
            DTOResult<ConsumerConfigDTO> dtoResult = JSONUtil.parse(result.content, DTOResult.class,
                    ConsumerConfigDTO.class);
            ConsumerConfigDTO consumerConfigDTO = dtoResult.getResult();
            if (consumerConfigDTO == null) {
                return;
            }
            // trace只支持动态开启，初始化失败时下次刷新重试，关闭需要重启应用生效
            if (Boolean.TRUE.equals(consumerConfigDTO.getTraceEnabled())) {
                super.setTraceEnabled(true);
                initTrace();
            }
            // 1.更新重试跳过时间戳
            if (consumerConfigDTO.getRetryMessageResetTo() != null &&
                    retryMessageResetTo != consumerConfigDTO.getRetryMessageResetTo()) {
                setRetryMessageResetTo(consumerConfigDTO.getRetryMessageResetTo());
            }
            // 2.更新消费是否暂停
            if (consumerConfigDTO.getPause() == null) { // 2.1.如果总配置为空，恢复消费
                tryToResume("pause is null");
            } else if (!consumerConfigDTO.getPause()) { // 2.2.如果总配置为不赞停，恢复消费
                tryToResume("pause is false");
            } else { // 2.3.总配置为暂停, 需要具体检测暂停实例
                // 没有具体实例配置，暂停所有实例
                if (consumerConfigDTO.getPauseConfig() == null || consumerConfigDTO.getPauseConfig().isEmpty()) {
                    tryToPause(false, "pause instance is empty");
                } else {
                    // 有具体实例配置，只暂停当前实例
                    if (consumerConfigDTO.getPauseConfig().containsKey(getClientId(started))) {
                        tryToPause(consumerConfigDTO.getPauseConfig().get(getMQClientInstance().getClientId()), "pause instance");
                    } else {
                        // 没有包含当前实例，恢复消费
                        tryToResume("not contains current instance");
                    }
                }
            }
            // 3.更新限速
            if (consumerConfigDTO.getEnableRateLimit() != null &&
                    isEnableRateLimit() != consumerConfigDTO.getEnableRateLimit()) {
                setEnableRateLimit(consumerConfigDTO.getEnableRateLimit());
            }
            if (consumerConfigDTO.getPermitsPerSecond() != null) {
                int rate = consumerConfigDTO.getPermitsPerSecond().intValue();
                if (getRate() != rate) {
                    setRate(rate);
                }
            }
            // 更新重试消息跳过的key
            setRetryMessageSkipKey(consumerConfigDTO.getRetryMessageSkipKey());
        } catch (Throwable ignored) {
            logger.warn("fetch consumer config err", ignored);
        }
    }

    public void shutdown() {
        DefaultMQPushConsumerImpl innerConsumer = consumer.getDefaultMQPushConsumerImpl();
        if (ServiceState.RUNNING != innerConsumer.getServiceState()) {
            logger.info("conusmer:{} state is {}, no need shutdown", getGroup(), innerConsumer.getServiceState());
            return;
        }
        // 1.首先关闭rebalance线程，不再接受新的队列变更等。
        ServiceThread thread = getField(MQClientInstance.class, "rebalanceService", innerConsumer.getmQClientFactory());
        thread.shutdown();
        // 2.接着标记拉取线程停止，不直接关闭是为了把拉下来的消息消费完毕。
        PullMessageService pull = innerConsumer.getmQClientFactory().getPullMessageService();
        pull.makeStop();
        // 4.如下为正常关闭流程
        consumer.shutdown();
        rateLimiter.shutdown();
        if (clientConfigScheduledExecutorService != null) {
            clientConfigScheduledExecutorService.shutdown();
        }
        super.shutdown();
    }

    /**
     * 启动后，初始化某些逻辑
     */
    public void initAfterStart() throws MQClientException {
        // 注册私有处理器
        RemotingClient remotingClient = getMQClientInstance().getMQClientAPIImpl().getRemotingClient();
        SohuClientRemotingProcessor processor = new SohuClientRemotingProcessor(this);
        remotingClient.registerProcessor(RequestCode.GET_CONSUMER_RUNNING_INFO, processor, null);
        // 处理启动偏移量
        if (resetOffsetWhenBoot) {
            resetOffsetWhenBoot();
        }
        // 设置clientId
        messageConsumer.setClientId(getMQClientInstance().getClientId());
    }

    public void resetOffsetWhenBoot() {
        try {
            Set<MessageQueue> mqs = null;
            while (true) {
                mqs = consumer.fetchSubscribeMessageQueues(getTopic());
                if (mqs == null || mqs.size() == 0) {
                    logger.info("{} wait for fetchSubscribeMessageQueues", getGroup());
                    Thread.sleep(1000);
                } else {
                    break;
                }
            }
            for (MessageQueue mq : mqs) {
                long offset = searchOffset(mq);
                if (offset < 0) {
                    logger.warn("{} {}'s offset is {}, ignore", getGroup(), mq, offset);
                    continue;
                }
                logger.info("{} {}'s offset reset to {}", getGroup(), mq, offset);
                consumer.getDefaultMQPushConsumerImpl().updateConsumeOffset(mq, offset);
            }
            consumer.getOffsetStore().persistAll(mqs);
            consumer.resume();
        } catch (Exception e) {
            logger.warn("{} resetOffsetByTimeStamp err", getGroup(), e);
        }
    }

    public long searchOffset(MessageQueue mq) throws MQClientException {
        if (resetOffsetTimestamp > 0) {
            return consumer.searchOffset(mq, resetOffsetTimestamp);
        }
        if (resetQueueOffsetMap != null) {
            Long offset = resetQueueOffsetMap.get(mq);
            if (offset == null) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * 获取类的字段实例
     * 
     * @param clz
     * @param field
     * @param obj
     * @return
     */
    @SuppressWarnings("unchecked")
    private <T> T getField(Class<?> clz, String field, Object obj) {
        try {
            Field f = clz.getDeclaredField(field);
            f.setAccessible(true);
            return (T) f.get(obj);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    /**
     * Batch consumption size 不建议设置该值，采用默认即可
     * 
     * @param consumeMessageBatchMaxSize
     */
    @Deprecated
    public void setConsumeMessageBatchMaxSize(int consumeMessageBatchMaxSize) {
        if (consumeMessageBatchMaxSize <= 0) {
            return;
        }
        // 批量消息消费才允许设置
        if (consumerCallback == null && batchConsumerCallback != null) {
            consumer.setConsumeMessageBatchMaxSize(consumeMessageBatchMaxSize);
        }
    }

    public void setConsumeFromWhere(ConsumeFromWhere consumeFromWhere) {
        consumer.setConsumeFromWhere(consumeFromWhere);
    }

    public void setReconsume(boolean reconsume) {
        this.reconsume = reconsume;
    }

    @SuppressWarnings("rawtypes")
    public void setConsumerCallback(ConsumerCallback consumerCallback) {
        this.consumerCallback = consumerCallback;
    }

    public void setConsumeTimestamp(String consumeTimestamp) {
        consumer.setConsumeTimestamp(consumeTimestamp);
    }

    public DefaultMQPushConsumer getConsumer() {
        return consumer;
    }

    /**
     * 设置消费线程数
     */
    public void setConsumeThread(int num) {
        setConsumeThreadMin(num);
        setConsumeThreadMax(num);
    }

    /**
     * 消费线程数，默认20
     * 
     * @param num
     */
    public void setConsumeThreadMin(int num) {
        if (num <= 0) {
            return;
        }
        consumer.setConsumeThreadMin(num);
    }

    /**
     * 消费线程数，默认20 该参数无用
     * 
     * @param num
     */
    @Deprecated
    public void setConsumeThreadMax(int num) {
        if (num <= 0) {
            return;
        }
        consumer.setConsumeThreadMax(num);
    }

    /**
     * 一次拉取多少个消息 ，默认32
     * 
     * @param size
     */
    public void setPullBatchSize(int size) {
        if (size < 0) {
            return;
        }
        consumer.setPullBatchSize(size);
    }

    /**
     * queue中缓存多少个消息时进行流控 ，默认1000
     * 
     * @param size
     */
    public void setPullThresholdForQueue(int size) {
        if (size < 0) {
            return;
        }
        consumer.setPullThresholdForQueue(size);
    }

    /**
     * queue中缓存多少M消息时进行流控 ，默认100
     * 
     * @param size
     */
    public void setPullThresholdSizeForQueue(int size) {
        if (size < 0) {
            return;
        }
        consumer.setPullThresholdSizeForQueue(size);
    }

    /**
     * topic维度缓存多少个消息时进行流控 ，默认-1，不限制
     * 
     * @param size
     */
    public void setPullThresholdForTopic(int size) {
        if (size < 0) {
            return;
        }
        consumer.setPullThresholdForTopic(size);
    }

    /**
     * topic维度缓存多少M消息时进行流控 ，默认-1，不限制
     * 
     * @param size
     */
    public void setPullThresholdSizeForTopic(int size) {
        if (size < 0) {
            return;
        }
        consumer.setPullThresholdSizeForTopic(size);
    }

    /**
     * 拉取消息的时间间隔，毫秒，默认为0
     * 
     * @param pullInterval
     */
    public void setPullInterval(int pullInterval) {
        consumer.setPullInterval(pullInterval);
    }

    @SuppressWarnings("rawtypes")
    public ConsumerCallback getConsumerCallback() {
        return consumerCallback;
    }

    @SuppressWarnings("unchecked")
    public <T, C> BatchConsumerCallback<T, C> getBatchConsumerCallback() {
        return (BatchConsumerCallback<T, C>) batchConsumerCallback;
    }

    @SuppressWarnings({"rawtypes"})
    public void setBatchConsumerCallback(BatchConsumerCallback batchConsumerCallback) {
        this.batchConsumerCallback = batchConsumerCallback;
    }

    public void setMessageModelToBroadcasting() {
        consumer.setMessageModel(MessageModel.BROADCASTING);
    }

    public String getSubExpression() {
        return subExpression;
    }

    public void setSubExpression(String subExpression) {
        this.subExpression = subExpression;
    }

    /**
     * 订阅tag
     */
    public RocketMQConsumer subscribeTag(String tag) {
        if (tags == null) {
            tags = new HashSet<>();
        }
        tags.add(tag);
        return this;
    }

    public void setDebug(boolean debug) {
        this.debug = debug;
    }

    public boolean isDebug() {
        return debug;
    }

    public boolean isReconsume() {
        return reconsume;
    }

    public void setConsumeOrderly(boolean consumeOrderly) {
        this.consumeOrderly = consumeOrderly;
    }

    @Override
    protected int role() {
        return CONSUMER;
    }

    @Override
    protected void registerTraceDispatcher(AsyncTraceDispatcher traceDispatcher) {
        consumer.getDefaultMQPushConsumerImpl().registerConsumeMessageHook(
                new ConsumeMessageTraceHookImpl(traceDispatcher));
    }

    /**
     * traceEnabled is controlled by MQCloud
     * 
     * @param traceEnabled
     */
    @Deprecated
    public void setTraceEnabled(boolean traceEnabled) {
    }

    /**
     * Maximum amount of time in minutes a message may block the consuming
     * thread.
     */
    public void setConsumeTimeout(long consumeTimeout) {
        if (consumeTimeout <= 0) {
            return;
        }
        consumer.setConsumeTimeout(consumeTimeout);
    }

    /**
     * 是否开启vip通道
     * 
     * @param vipChannelEnabled
     */
    public void setVipChannelEnabled(boolean vipChannelEnabled) {
        consumer.setVipChannelEnabled(vipChannelEnabled);
    }

    public long getRetryMessageResetTo() {
        return retryMessageResetTo;
    }

    public void setRetryMessageResetTo(long retryMessageResetTo) {
        logger.info("topic:{}'s consumer:{} retryMessageReset {}->{}", getTopic(), getGroup(), this.retryMessageResetTo,
                retryMessageResetTo);
        this.retryMessageResetTo = retryMessageResetTo;
    }

    public String getRetryMessageSkipKey() {
        return retryMessageSkipKey;
    }

    public void setRetryMessageSkipKey(String retryMessageSkipKey) {
        if (this.retryMessageSkipKey == retryMessageSkipKey) {
            return;
        }
        if (this.retryMessageSkipKey != null && this.retryMessageSkipKey.equals(retryMessageSkipKey)) {
            return;
        }
        if (retryMessageSkipKey != null && retryMessageSkipKey.equals(this.retryMessageSkipKey)) {
            return;
        }
        logger.info("topic:{}'s consumer:{} retryMessageSkipKey {}->{}", getTopic(), getGroup(),
                this.retryMessageSkipKey, retryMessageSkipKey);
        this.retryMessageSkipKey = retryMessageSkipKey;
    }

    /**
     * 最大重新消费次数 默认为16次
     * 
     * @param maxReconsumeTimes
     */
    public void setMaxReconsumeTimes(int maxReconsumeTimes) {
        consumer.setMaxReconsumeTimes(maxReconsumeTimes);
    }

    public RateLimiter getRateLimiter() {
        return rateLimiter;
    }

    public void setRateLimiter(RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    /**
     * 设置速率
     * 
     * @param permitsPerSecond
     */
    public void setRate(int permitsPerSecond) {
        if (permitsPerSecond < 1) {
            logger.warn("topic:{}'s consumer:{} qps:{} must >= 1", getTopic(), getGroup(), permitsPerSecond);
            return;
        }
        rateLimiter.setRate(permitsPerSecond);
    }

    public int getRate() {
        return rateLimiter.getRate();
    }

    public void tryToResume(String flag) {
        if (isPause()) {
            logger.info("topic:{}'s consumer:{} pause:{} try to resume, flag:{}", getTopic(), getGroup(), isPause(), flag);
            register();
            setPause(false);
        }
    }

    public void tryToPause(Boolean unregister, String flag) {
        if (!isPause()) {
            logger.info("topic:{}'s consumer:{} pause:{} try to pause, unregister:{}, flag:{}", getTopic(), getGroup(), isPause(), unregister, flag);
            setPause(true);
            if (unregister != null && unregister) {
                unregister();
            }
        }
    }

    public void setPause(boolean pause) {
        logger.info("topic:{}'s consumer:{} pause changed: {}->{}", getTopic(), getGroup(), isPause(), pause);
        this.pause = pause;
        if (!pause) {
            messageConsumer.resume();
        }
    }

    public boolean isPause() {
        return pause;
    }

    public void unregister() {
        logger.info("{} unregister:{}", getGroup(), getMQClientInstance().getClientId());
        getMQClientInstance().unregisterConsumer(getGroup());
    }

    public void register() {
        logger.info("{} register:{}", getGroup(), getMQClientInstance().getClientId());
        getMQClientInstance().registerConsumer(getGroup(), consumer.getDefaultMQPushConsumerImpl());
    }

    public MQClientInstance getMQClientInstance() {
        return consumer.getDefaultMQPushConsumerImpl().getmQClientFactory();
    }

    public String getClientId(boolean started) {
        if (started) {
            return getMQClientInstance().getClientId();
        }
        if (consumer.getMessageModel() == CLUSTERING) {
            consumer.changeInstanceNameToPID();
        }
        return consumer.buildMQClientId();
    }

    public void setEnableRateLimit(boolean enableRateLimit) {
        if (rateLimiter instanceof SwitchableRateLimiter) {
            ((SwitchableRateLimiter) rateLimiter).setEnabled(enableRateLimit);
        }
    }

    public boolean isEnableRateLimit() {
        if (rateLimiter instanceof SwitchableRateLimiter) {
            return ((SwitchableRateLimiter) rateLimiter).isEnabled();
        }
        return false;
    }

    @Deprecated
    public void setShutdownWaitMaxMillis(long shutdownWaitMaxMillis) {
    }

    /**
     * 初始化漏桶限速器
     */
    public void initLeakyBucketRateLimiter() {
        initRateLimiter(new LeakyBucketRateLimiter(group, 2 * consumer.getConsumeThreadMin(),
                Constant.LIMIT_CONSUME_TPS, TimeUnit.SECONDS));
    }

    /**
     * 初始化令牌桶限速器
     */
    public void initTokenBucketRateLimiter() {
        initRateLimiter(new TokenBucketRateLimiter(Constant.LIMIT_CONSUME_TPS));
    }

    public boolean isEnableStats() {
        return enableStats;
    }

    public void setEnableStats(boolean enableStats) {
        this.enableStats = enableStats;
    }

    /**
     * 初始化限速器
     * 
     * @param rateLimiter
     */
    public void initRateLimiter(RateLimiter rateLimiter) {
        SwitchableRateLimiter switchableRateLimiter = new SwitchableRateLimiter();
        switchableRateLimiter.setName(group);
        switchableRateLimiter.setRateLimiter(rateLimiter);
        this.rateLimiter = switchableRateLimiter;
    }

    public Class<?> getConsumerParameterTypeClass() {
        return consumerParameterTypeClass;
    }

    public void setConsumerParameterTypeClass(Class clz){
        this.consumerParameterTypeClass = clz;
    }

    public void initConsumerParameterTypeClass() {
        if (consumerParameterTypeClass == null) {
            consumerParameterTypeClass = detectConsumerParameterTypeClass();
        }
    }

    /**
     * 获取消费者参数类型
     * 
     * @return
     */
    private Class<?> detectConsumerParameterTypeClass() {
        try {
            if (getConsumerCallback() != null) {
                return _getConsumerParameterTypeClass();
            }
            return _getBatchConsumerParameterTypeClass();
        } catch (Throwable e) {
            logger.warn("ignore, detect consumer parameter type failed:{}", e.toString());
        }
        return null;
    }

    /**
     * 获取消费者参数类型
     * 
     * @return
     */
    private Class<?> _getConsumerParameterTypeClass() {
        Method[] methods = getConsumerCallback().getClass().getMethods();
        for (Method method : methods) {
            if (!"call".equals(method.getName())) {
                continue;
            }
            if (!Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            if (!method.getReturnType().equals(Void.TYPE)) {
                continue;
            }
            Class<?>[] parameterTypes = method.getParameterTypes();
            if (parameterTypes.length != 2) {
                continue;
            }
            if (MessageExt.class != parameterTypes[1]) {
                continue;
            }
            logger.info("consumer:{}'s parameterTypeClass:{}", getGroup(), parameterTypes[0].getName());
            return parameterTypes[0];
        }
        return null;
    }

    /**
     * 获取消费者参数类型
     * 
     * @return
     */
    private Class<?> _getBatchConsumerParameterTypeClass() {
        Method[] methods = getBatchConsumerCallback().getClass().getMethods();
        for (Method method : methods) {
            if (!"call".equals(method.getName())) {
                continue;
            }
            if (!Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            if (!method.getReturnType().equals(Void.TYPE)) {
                continue;
            }
            Class<?>[] parameterTypes = method.getParameterTypes();
            if (parameterTypes.length != 1) {
                continue;
            }
            if (List.class != parameterTypes[0]) {
                continue;
            }

            Type[] interfaceTypes = getBatchConsumerCallback().getClass().getGenericInterfaces();
            Type type;
            if (interfaceTypes.length == 0) {
                type = getBatchConsumerCallback().getClass().getGenericSuperclass();
            } else {
                type = interfaceTypes[0];
            }
            Class<?> clz = null;
            if (ParameterizedType.class.isAssignableFrom(type.getClass())) {
                clz = (Class<?>) (((ParameterizedType) type).getActualTypeArguments())[0];
            }
            logger.info("consumer:{}'s parameterTypeClass:{}", getGroup(), clz);
            return clz;
        }
        return null;
    }

    private IMessageConsumer<?> detectMessageConsumer() {
        if (getConsumerCallback() != null) {
            if (getRedis() != null) {
                if (CLUSTERING.equals(consumer.getMessageModel())) {
                    return new DeduplicateSingleMessageConsumer<>(this);
                } else {
                    logger.warn("consume message model is broadcasting, cannot use deduplication!");
                }
            }
            return new SingleMessageConsumer<>(this);
        }
        return new BatchMessageConsumer<>(this);
    }

    public boolean isDeduplicate() {
        return deduplicate;
    }

    public void setDeduplicate(boolean deduplicate) {
        this.deduplicate = deduplicate;
    }

    public int getDeduplicateWindowSeconds() {
        return deduplicateWindowSeconds;
    }

    public void setDeduplicateWindowSeconds(int deduplicateWindowSeconds) {
        this.deduplicateWindowSeconds = deduplicateWindowSeconds;
    }

    public IRedis getRedis() {
        return redis;
    }

    /**
     * 设置redis实例，用于幂等消费，请用 @RedisBuilder 构建 @IRedis 实例
     * 
     * @param redis
     */
    public void setRedis(IRedis redis) {
        this.redis = redis;
    }

    public IMessageConsumer<?> getMessageConsumer() {
        return messageConsumer;
    }

    public boolean isConsumeOrderly() {
        return consumeOrderly;
    }

    /**
     * 消费某段时间的消息
     * 
     * @param start
     * @param end
     * @return
     */
    public void consumeMessage(String topic, String consumer, long start, long end) {
        if (!getGroup().equals(consumer)) {
            logger.warn("consumeMessage topic:{} {}!={}", getTopic(), consumer, getGroup());
            return;
        }
        new TimespanConsumer(this, getTopic(), start, end).start();
    }

    @Override
    protected void initAffinity() {
        super.initAffinity();
        if (!getClusterInfoDTO().isBroadcast() && isAffinityEnabled()) {
            try {
                consumer.setAllocateMessageQueueStrategy(new AllocateMessageQueueByAffinity());
                logger.info("{} initAffinity affinityBrokerSuffix:{}", group, getAffinityBrokerSuffix());
            } catch (Exception e) {
                logger.error("initAffinity error", e);
            }
        }
    }

    public long getConsumeFromTimestampWhenBoot() {
        return resetOffsetTimestamp;
    }

    public void setConsumeFromTimestampWhenBoot(long resetOffsetTimestamp) {
        if (resetOffsetTimestamp > 0) {
            this.resetOffsetTimestamp = resetOffsetTimestamp;
            resetOffsetWhenBoot = true;
        }
    }

    public void setConsumeFromMaxOffsetWhenBoot() {
        setConsumeFromTimestampWhenBoot(System.currentTimeMillis() + 10 * 1000);
    }

    @Override
    public void setAclRPCHook(RPCHook rpcHook) {
        try {
            Field rpcHookField = DefaultMQPushConsumerImpl.class.getDeclaredField("rpcHook");
            rpcHookField.setAccessible(true);
            rpcHookField.set(consumer.getDefaultMQPushConsumerImpl(), rpcHook);
        } catch (Exception e) {
            throw new RuntimeException("setAcl error, group:" + getGroup());
        }
    }

    @Override
    protected Object getMQClient() {
        return consumer;
    }

    @Override
    public ServiceState getServiceState() {
        return consumer.getDefaultMQPushConsumerImpl().getServiceState();
    }

    public ThreadPoolExecutor getConsumeExecutor() {
        return consumer.getConsumeExecutor();
    }

    public void setConsumeExecutor(ThreadPoolExecutor consumeExecutor) {
        consumer.setConsumeExecutor(consumeExecutor);
    }

    public int getConsumeThreadMax() {
        return consumer.getConsumeThreadMax();
    }

    public int getConsumeThreadMin() {
        return consumer.getConsumeThreadMin();
    }

    public void setMessageModel(MessageModel messageModel) {
        consumer.setMessageModel(messageModel);
    }

    public void setResetQueueOffsetMap(Map<MessageQueue, Long> resetQueueOffsetMap) {
        this.resetQueueOffsetMap = resetQueueOffsetMap;
    }

    @Override
    protected Map<String, String> initRequestParams() {
        Map<String, String> params = super.initRequestParams();
        params.put("consumeWay", CLUSTERING == consumer.getMessageModel() ?
                String.valueOf(Constant.CLUSTERING) : String.valueOf(Constant.BROADCAST));
        return params;
    }

    public ScheduledExecutorService getStatsScheduledExecutorService() {
        return statsScheduledExecutorService;
    }

    public void useGlobalExecutorService() {
        useGlobalConsumerConfigExecutorService();
        useGlobalMsgReConsumeExecutorService();
        if (!MixAll.isLmq(group)) {
            useGlobalCleanExpireMsgExecutorService();
        }
        useGlobalConsumeExecutorService();
        if (enableStats) {
            useGlobalStatsScheduledExecutorService();
        }
    }

    public void useGlobalStatsScheduledExecutorService() {
        statsScheduledExecutorService = GlobalExecutor.buildScheduledExecutor("ConsumeStats", group);
    }

    public void useGlobalConsumerConfigExecutorService() {
        clientConfigScheduledExecutorService = GlobalExecutor.buildUpdateConsumerConfigExecutorService(group);
    }

    public void useGlobalMsgReConsumeExecutorService() {
        consumer.setMsgReConsumeExecutorService(GlobalExecutor.buildMsgReConsumeExecutorService(group));
    }

    public void useGlobalCleanExpireMsgExecutorService() {
        consumer.setCleanExpireMsgExecutorService(GlobalExecutor.buildCleanExpireMsgExecutorService(group));
    }

    public void useGlobalConsumeExecutorService() {
        consumer.setConsumeExecutor(
                (ThreadPoolExecutor) GlobalExecutor.buildExecutor("GlobalConsumeMessage"));
    }
}
