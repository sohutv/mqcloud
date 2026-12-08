package com.sohu.tv.mq.rocketmq;

import com.sohu.index.tv.mq.common.PullResponse;
import com.sohu.index.tv.mq.common.PullResponse.Status;
import com.sohu.tv.mq.common.AbstractConfig;
import com.sohu.tv.mq.header.SohuGetTopicStatsInfoRequestHeader;
import com.sohu.tv.mq.rocketmq.limiter.NoneBlockingRateLimiter;
import com.sohu.tv.mq.trace.ClientHostThreadLocal;
import com.sohu.tv.mq.trace.ConsumeMessageWithBornHostTraceHookImpl;
import com.sohu.tv.mq.util.JSONUtil;
import org.apache.rocketmq.client.consumer.DefaultMQPullConsumer;
import org.apache.rocketmq.client.consumer.PullResult;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.impl.FindBrokerResult;
import org.apache.rocketmq.client.impl.consumer.DefaultMQPullConsumerImpl;
import org.apache.rocketmq.client.impl.factory.MQClientInstance;
import org.apache.rocketmq.client.trace.AsyncTraceDispatcher;
import org.apache.rocketmq.client.trace.hook.ConsumeMessageTraceHookImpl;
import org.apache.rocketmq.common.MixAll;
import org.apache.rocketmq.common.ServiceState;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.RPCHook;
import org.apache.rocketmq.remoting.exception.RemotingException;
import org.apache.rocketmq.remoting.protocol.RemotingCommand;
import org.apache.rocketmq.remoting.protocol.RequestCode;
import org.apache.rocketmq.remoting.protocol.admin.TopicStatsTable;
import org.apache.rocketmq.remoting.protocol.header.TopicWatchResponseHeader;
import org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * @author: yongfeigao
 * @date: 2022/5/30 11:09
 */
public class RocketMQPullConsumer extends AbstractConfig {
    // 消费者
    protected DefaultMQPullConsumer consumer;

    // 每批消息消最大拉取量
    private int maxPullSize = 32;

    // 每批消息消费超时毫秒
    private long consumeTimeoutInMillis = 5 * 60 * 1000;

    // 是否暂停消费
    private boolean pause;

    private boolean watchEnabled;

    private NoneBlockingRateLimiter rateLimiter;

    protected MQClientInstance mqClientInstance;

    public RocketMQPullConsumer() {
    }

    public RocketMQPullConsumer(String group, String topic) {
        construct(group, topic);
    }

    /**
     * 初始化
     */
    public RocketMQPullConsumer construct(String group, String topic) {
        setTopic(topic);
        setGroup(group);
        consumer = new DefaultMQPullConsumer(group);
        rateLimiter = new NoneBlockingRateLimiter(1024);
        consumer.setEnableStreamRequestType(false);
        setShareMQClientInstance(true);
        return this;
    }

    public void start() {
        try {
            registerTopics(topic);
            // 初始化配置
            initConfig(consumer);
            if (getClusterInfoDTO().isBroadcast()) {
                consumer.setMessageModel(MessageModel.BROADCASTING);
            }
            // 消费者启动
            consumer.start();
            setMQClientInstance();
            // init after start
            initAfterStart();
            logger.info("topic:{} group:{} start", getTopic(), group);
        } catch (MQClientException e) {
            logger.error(e.getMessage(), e);
        }
    }

    public void registerTopics(String topic) {
        Set<String> registerTopics = new HashSet<>();
        registerTopics.add(topic);
        consumer.setRegisterTopics(registerTopics);
    }

    /**
     * 启动后，初始化某些逻辑
     */
    public void initAfterStart() throws MQClientException {

    }

    public PullResponse pull(MessageQueue mq, long offset) throws MQBrokerException, RemotingException, InterruptedException, MQClientException {
        return pull(mq, offset, null);
    }

    public PullResponse pull(MessageQueue mq, long offset, String clientHost)
            throws MQClientException, RemotingException, MQBrokerException, InterruptedException {
        return pull(mq, offset, maxPullSize, clientHost);
    }

    /**
     * 拉取消息
     */
    public PullResponse pull(MessageQueue mq, long offset, int maxNums, String clientHost)
            throws MQClientException, RemotingException, MQBrokerException, InterruptedException {
        if (isPause()) {
            return PullResponse.build(Status.PAUSED);
        }
        // 执行限速
        if (!rateLimiter.acquire()) {
            return PullResponse.build(Status.RATE_LIMITED);
        }
        ClientHostThreadLocal.set(clientHost);
        PullResult rullResult = null;
        try {
            rullResult = consumer.pull(mq, "*", offset, maxNums);
        } finally {
            if (clientHost != null) {
                ClientHostThreadLocal.remove();
            }
        }
        // 执行限速统计
        if (rullResult.getMsgFoundList() != null) {
            int size = rullResult.getMsgFoundList().size();
            if (size > 0) {
                rateLimiter.acquire(size);
            }
        }
        return PullResponse.build(rullResult);
    }

    public TopicWatchResponseHeader watch(String topic, String brokerName, Map<Integer, Long> queueOffsetSnapshot)
            throws MQClientException, RemotingException, MQBrokerException, InterruptedException {
        return consumer.watch(topic, brokerName, queueOffsetSnapshot, consumer.getConsumerTimeoutMillisWhenSuspend(),
                consumer.getBrokerSuspendMaxTimeMillis());
    }

    public TopicWatchResponseHeader watch(String topic, String brokerName, Map<Integer, Long> queueOffsetSnapshot,
                                          long consumerTimeoutMillisWhenSuspend, long brokerSuspendMaxTimeMillis)
            throws MQClientException, RemotingException, MQBrokerException, InterruptedException {
        return consumer.watch(topic, brokerName, queueOffsetSnapshot, consumerTimeoutMillisWhenSuspend,
                brokerSuspendMaxTimeMillis);
    }

    public boolean isRunning() {
        return ServiceState.RUNNING == consumer.getDefaultMQPullConsumerImpl().getServiceState();
    }

    public void shutdown() {
        consumer.shutdown();
    }

    /**
     * 反序列化为String
     *
     * @param me
     * @return
     * @throws Exception
     */
    public String deserialize(MessageExt me) throws Exception {
        Object msgObj = getMessageSerializer().deserialize(me.getBody());
        if (msgObj instanceof String) {
            return (String) msgObj;
        }
        return JSONUtil.toJSONString(msgObj);
    }

    public DefaultMQPullConsumer getConsumer() {
        return consumer;
    }

    public int getMaxPullSize() {
        return maxPullSize;
    }

    public void setMaxPullSize(int maxPullSize) {
        this.maxPullSize = maxPullSize;
    }

    public long getConsumeTimeoutInMillis() {
        return consumeTimeoutInMillis;
    }

    public void setConsumeTimeoutInMillis(long consumeTimeoutInMillis) {
        this.consumeTimeoutInMillis = consumeTimeoutInMillis;
    }

    public boolean isPause() {
        return pause;
    }

    public void setPause(boolean pause) {
        this.pause = pause;
    }

    public boolean isWatchEnabled() {
        return watchEnabled;
    }

    public void setWatchEnabled(boolean watchEnabled) {
        this.watchEnabled = watchEnabled;
    }

    @Override
    public int role() {
        return CONSUMER;
    }

    public NoneBlockingRateLimiter getRateLimiter() {
        return rateLimiter;
    }

    @Override
    public void setAclRPCHook(RPCHook rpcHook) {
        try {
            Field rpcHookField = DefaultMQPullConsumerImpl.class.getDeclaredField("rpcHook");
            rpcHookField.setAccessible(true);
            rpcHookField.set(consumer.getDefaultMQPullConsumerImpl(), rpcHook);
        } catch (Exception e) {
            throw new RuntimeException("setAcl error, group:" + getGroup());
        }
    }

    @Override
    protected Object getMQClient() {
        return consumer;
    }

    @Override
    protected void registerTraceDispatcher(AsyncTraceDispatcher traceDispatcher) {
        consumer.getDefaultMQPullConsumerImpl().registerConsumeMessageHook(new ConsumeMessageWithBornHostTraceHookImpl());
        consumer.getDefaultMQPullConsumerImpl().registerConsumeMessageHook(new ConsumeMessageTraceHookImpl(traceDispatcher));
    }

    /**
     * 获取订阅的broker地址
     */
    public Set<String> findBrokerAddressInSubscribe() {
        Set<String> brokers = new HashSet<>();
        try {
            Set<MessageQueue> messageQueues = consumer.fetchSubscribeMessageQueues(topic);
            for (MessageQueue mq : messageQueues) {
                FindBrokerResult findBrokerResult = mqClientInstance.findBrokerAddressInSubscribe(
                        mqClientInstance.getBrokerNameFromMessageQueue(mq),
                        consumer.getDefaultMQPullConsumerImpl().getPullAPIWrapper().recalculatePullFromWhichNode(mq), false);
                if (findBrokerResult != null) {
                    brokers.add(findBrokerResult.getBrokerAddr());
                }
            }
        } catch (Exception e) {
            logger.error("findBrokerAddressInSubscribe:{} error", group, e);
        }
        return brokers;
    }

    /**
     * 获取订阅的broker地址
     */
    public String findBrokerAddressInSubscribe(MessageQueue mq) {
        try {
            FindBrokerResult findBrokerResult = mqClientInstance.findBrokerAddressInSubscribe(
                    mqClientInstance.getBrokerNameFromMessageQueue(mq),
                    consumer.getDefaultMQPullConsumerImpl().getPullAPIWrapper().recalculatePullFromWhichNode(mq), false);
            if (findBrokerResult != null) {
                return findBrokerResult.getBrokerAddr();
            }
        } catch (Exception e) {
            logger.error("findBrokerAddressInSubscribe:{} error", group, e);
        }
        return null;
    }

    /**
     * 获取topic统计信息
     */
    public TopicStatsTable getTopicStatsTable(String brokerAddr) {
        try {
            SohuGetTopicStatsInfoRequestHeader requestHeader = new SohuGetTopicStatsInfoRequestHeader();
            requestHeader.setTopic(getTopic());
            requestHeader.setOnlyOffset(true);
            RemotingCommand request = RemotingCommand.createRequestCommand(RequestCode.GET_TOPIC_STATS_INFO, requestHeader);
            RemotingCommand response = mqClientInstance.getMQClientAPIImpl().getRemotingClient().invokeSync(
                    MixAll.brokerVIPChannel(mqClientInstance.getClientConfig().isVipChannelEnabled(), brokerAddr), request, 3000);
            switch (response.getCode()) {
                case 0:
                    TopicStatsTable topicStatsTable = (TopicStatsTable) TopicStatsTable.decode(response.getBody(), TopicStatsTable.class);
                    return topicStatsTable;
            }
        } catch (Exception e) {
            logger.error("getTopicStatsTable:{} error", group, e);
        }
        return null;
    }

    /**
     * 获取MQClientInstance
     */
    public void setMQClientInstance() {
        try {
            DefaultMQPullConsumerImpl mqMQPullConsumerImpl = consumer.getDefaultMQPullConsumerImpl();
            Field field = DefaultMQPullConsumerImpl.class.getDeclaredField("mQClientFactory");
            field.setAccessible(true);
            mqClientInstance = (MQClientInstance) field.get(mqMQPullConsumerImpl);
        } catch (Exception e) {
            logger.error("getMQClientInstance:{} error", group, e);
        }
    }

    @Override
    public ServiceState getServiceState() {
        return consumer.getDefaultMQPullConsumerImpl().getServiceState();
    }

    public Set<MessageQueue> fetchSubscribeMessageQueues() throws MQClientException {
        return consumer.fetchSubscribeMessageQueues(getTopic());
    }

    public DefaultMQPullConsumerImpl getDefaultMQPullConsumerImpl() {
        return consumer.getDefaultMQPullConsumerImpl();
    }
}
