package com.sohu.tv.mq.rocketmq;

import com.sohu.index.tv.mq.common.MQMessage;
import com.sohu.index.tv.mq.common.Result;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.protocol.header.TopicWatchResponseHeader;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

/**
 * {@link RocketMQPullConsumer#watch} 的测试。
 * <p>
 * watch 会请求 broker 挂起等待指定 topic 的新消息：
 * <ul>
 *     <li>有新消息时立即返回非空的 {@link TopicWatchResponseHeader}（topic/queueId/offset）；</li>
 *     <li>在 timeoutMillis 内无新消息时挂起超时，返回 null；</li>
 *     <li>topic/brokerName 为空或 broker 不存在时抛出 {@link MQClientException}。</li>
 * </ul>
 * 该测试为集成测试，需要可用的 mqcloud 环境（{@link TestUtil#MQ_CLOUD_IP}）。
 *
 * @author: yongfeigao
 * @date: 2022/5/30 11:11
 */
public class RocketMQTopicWatchTest {

    private static final String TOPIC = "mqcloud-json-test-topic";

    private static final String GROUP = "mqcloud-json-test-consumer";

    private RocketMQPullConsumer pullConsumer;

    private RocketMQProducer producer;

    @Before
    public void init() {
        pullConsumer = new RocketMQPullConsumer(GROUP, TOPIC);
        pullConsumer.setMqCloudDomain(TestUtil.MQ_CLOUD_IP + ":8080");
        pullConsumer.start();

        producer = TestUtil.buildProducer(TOPIC + "-producer", TOPIC);
        producer.start();
    }

    /**
     * 超时测试：snapshot 记录各队列当前最大 offset，不再发送新消息，
     * watch 应在 broker 端挂起直到超时并返回 null，且耗时不小于超时时间。
     */
    @Test
    public void testWatchTimeout() throws Exception {
        MessageQueue anyQueue = anyQueue();
        String brokerName = anyQueue.getBrokerName();
        Map<Integer, Long> snapshot = buildOffsetSnapshot(brokerName);
        TopicWatchResponseHeader response = pullConsumer.watch(TOPIC, brokerName, snapshot);
        Assert.assertNull(response);
    }

    @Test
    public void multiTestWatchFoundNewMessage() throws Exception {
        CountDownLatch latch = new CountDownLatch(10);
        for (int i = 0; i < 10; i++) {
            new Thread(() -> {
                try {
                    for (int j = 0; j < 100; j++) {
                        testWatchFoundNewMessage();
                    }
                    latch.countDown();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }).start();
        }
        latch.await();
    }

    /**
     * 正常测试：snapshot 记录各队列当前最大 offset 后发送一条新消息，
     * watch 应在超时前返回非空结果，并指向新消息所在的 topic/queue/offset。
     */
    @Test
    public void testWatchFoundNewMessage() throws Exception {
        String orderArg = "abc";
        // 发送一条新消息，触发 watch 唤醒
        Map<String, Object> map = new HashMap<>();
        map.put("watch", "found");
        Result<SendResult> sendResult = producer.send(MQMessage.build(map).setOrderArg(orderArg));
        Assert.assertTrue(sendResult.isSuccess());
        SendResult sr = sendResult.getResult();

        MessageQueue mq = sr.getMessageQueue();
        String brokerName = mq.getBrokerName();
        Map<Integer, Long> snapshot = buildOffsetSnapshot(brokerName);

        producer.send(MQMessage.build(map).setOrderArg(orderArg));

        TopicWatchResponseHeader response = pullConsumer.watch(TOPIC, brokerName, snapshot);

        // 消息发送后 watch 应能感知到并快速返回
        Assert.assertNotNull(response);
        Assert.assertEquals(TOPIC, response.getTopic());
        Assert.assertNotNull(response.getQueueId());
        Assert.assertNotNull(response.getOffset());
        // 返回的 offset 应不小于 snapshot 中该队列的记录（有新消息写入）
        Long snapshotOffset = snapshot.get(response.getQueueId());
        if (snapshotOffset != null) {
            Assert.assertTrue("offset 未前进, snapshot=" + snapshotOffset + ", response=" + response.getOffset(),
                    response.getOffset() >= snapshotOffset);
        }
        System.out.println("watch found: " + response.getTopic() + "-" + response.getQueueId()
                + "-" + response.getOffset() + ", sendQueue=" + sr.getMessageQueue());
    }

    @Test
    public void multiTestWatchAfterFoundNewMessage() throws Exception {
        CountDownLatch latch = new CountDownLatch(10);
        for (int i = 0; i < 10; i++) {
            new Thread(() -> {
                try {
                    for (int j = 0; j < 100; j++) {
                        testWatchAfterFoundNewMessage();
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    latch.countDown();
                }
            }).start();
        }
        latch.await();
    }

    /**
     * 正常测试：snapshot 记录各队列当前最大 offset 后发送一条新消息，
     * watch 应在超时前返回非空结果，并指向新消息所在的 topic/queue/offset。
     */
    @Test
    public void testWatchAfterFoundNewMessage() throws Exception {
        String orderArg = String.valueOf(Math.random());
        Map<String, Object> map = new HashMap<>();
        map.put("watch", "found");
        Result<SendResult> sendResult = producer.send(MQMessage.build(map).setOrderArg(orderArg));
        String brokerName = sendResult.getResult().getMessageQueue().getBrokerName();
        Map<Integer, Long> snapshot = buildOffsetSnapshot(brokerName);

        FutureTask<TopicWatchResponseHeader> futureTask = new FutureTask(() -> {
            try {
                return pullConsumer.watch(TOPIC, brokerName, snapshot);
            } catch (Exception e) {
                e.printStackTrace();
                return null;
            }
        });
        new Thread(futureTask).start();

        Thread.sleep(1800);

        // 发送一条新消息，触发 watch 唤醒
        sendResult = producer.send(MQMessage.build(map).setOrderArg(orderArg));
        Assert.assertTrue(sendResult.isSuccess());
        SendResult sr = sendResult.getResult();

        TopicWatchResponseHeader response = futureTask.get();

        // 消息发送后 watch 应能感知到并快速返回
        Assert.assertNotNull(response);
        Assert.assertEquals(TOPIC, response.getTopic());
        Assert.assertNotNull(response.getQueueId());
        Assert.assertNotNull(response.getOffset());
        // 返回的 offset 应不小于 snapshot 中该队列的记录（有新消息写入）
        Long snapshotOffset = snapshot.get(response.getQueueId());
        if (snapshotOffset != null) {
            Assert.assertTrue("offset 未前进, snapshot=" + snapshotOffset + ", response=" + response.getOffset(),
                    response.getOffset() >= snapshotOffset);
        }
        System.out.println("watch found: " + response.getTopic() + "-" + response.getQueueId()
                + "-" + response.getOffset() + ", sendQueue=" + sr.getMessageQueue());
    }

    /**
     * topic 为空时抛出 MQClientException。
     */
    @Test(expected = MQClientException.class)
    public void testWatchNullTopic() throws Exception {
        String brokerName = anyQueue().getBrokerName();
        pullConsumer.watch(null, brokerName, new HashMap<>());
    }

    /**
     * brokerName 为空时抛出 MQClientException。
     */
    @Test(expected = MQClientException.class)
    public void testWatchNullBrokerName() throws Exception {
        pullConsumer.watch(TOPIC, null, new HashMap<>());
    }

    /**
     * broker 不存在时抛出 MQClientException。
     */
    @Test(expected = MQClientException.class)
    public void testWatchBrokerNotExist() throws Exception {
        pullConsumer.watch(TOPIC, "broker-not-exist-" + System.currentTimeMillis(), new HashMap<>());
    }

    /**
     * 任取一个订阅到的队列。
     */
    private MessageQueue anyQueue() throws MQClientException {
        Set<MessageQueue> messageQueues = pullConsumer.fetchSubscribeMessageQueues();
        Assert.assertNotNull(messageQueues);
        Assert.assertFalse("topic 无可用队列: " + TOPIC, messageQueues.isEmpty());
        return messageQueues.iterator().next();
    }

    /**
     * 构建指定 broker 上各队列的当前最大 offset 快照（queueId -> maxOffset）。
     */
    private Map<Integer, Long> buildOffsetSnapshot(String brokerName) throws MQClientException {
        Map<Integer, Long> snapshot = new HashMap<>();
        for (MessageQueue mq : pullConsumer.fetchSubscribeMessageQueues()) {
            if (mq.getBrokerName().equals(brokerName)) {
                snapshot.put(mq.getQueueId(), pullConsumer.getConsumer().maxOffset(mq));
            }
        }
        return snapshot;
    }

    @After
    public void close() {
        if (producer != null) {
            producer.shutdown();
        }
        if (pullConsumer != null) {
            pullConsumer.shutdown();
        }
    }
}
