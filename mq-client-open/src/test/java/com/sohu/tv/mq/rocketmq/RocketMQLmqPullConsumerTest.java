package com.sohu.tv.mq.rocketmq;

import com.sohu.index.tv.mq.common.MQMessage;
import com.sohu.index.tv.mq.common.PullResponse;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import static com.sohu.tv.mq.rocketmq.LmqProducerTest.LMQ_TOPIC1;
import static com.sohu.tv.mq.rocketmq.LmqProducerTest.TOPIC;

public class RocketMQLmqPullConsumerTest {
    private AtomicLong counter = new AtomicLong();

    private RocketMQLmqPullConsumer consumer;

    @Before
    public void init() {
        consumer = TestUtil.buildLMQPullConsumer("pullConsumer", TOPIC, LMQ_TOPIC1);
        consumer.start();
    }

    @Test
    public void test() throws Exception {
        pull(consumer, 10);
    }

    public void pull(RocketMQLmqPullConsumer consumer, int msgCount) {
        int pullCount = 0;
        while (pullCount != msgCount) {
            Set<MessageQueue> messageQueues = consumer.fetchSubscribeMessageQueues();
            if (messageQueues == null || messageQueues.isEmpty()) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    System.out.println("interrupted");
                }
                continue;
            }
            for (MessageQueue messageQueue : messageQueues) {
                try {
                    long offset = consumer.getConsumer().fetchConsumeOffset(messageQueue, false);
                    if (offset < 0) {
                        offset = 0;
                    }
                    PullResponse pullResponse = consumer.pull(messageQueue, offset);
                    switch (pullResponse.getStatus()) {
                        case FOUND:
                            List<MessageExt> msgs = pullResponse.getMsgList();
                            if (msgs == null || msgs.isEmpty()) {
                                continue;
                            }
                            pullCount += msgs.size();
                            counter.getAndAdd(msgs.size());
                            System.out.println(consumer.getGroup() + " pull " + msgs.size() + " messages, total: " + pullCount);
                            consumer.getConsumer().updateConsumeOffset(messageQueue, pullResponse.getNextOffset());
                            break;
                        case NO_NEW_MSG:
                        case OFFSET_ILLEGAL:
                        case NO_MATCHED_MSG:
                            consumer.getConsumer().updateConsumeOffset(messageQueue, pullResponse.getNextOffset());
                            Thread.sleep(1000);
                    }
                } catch (Exception e) {
                    System.out.println("pull error: " + e.getMessage());
                }
            }
        }
        consumer.shutdown();
    }

    @Test
    public void testMultiConsumer() throws InterruptedException {
        String liteTopic = "lmq-pull-";
        int consumerNum = 100;
        int begin = 0;
        int end = begin + consumerNum;
        for (int i = begin; i < end; i++) {
            String liteTopicName = liteTopic + i;
            RocketMQLmqPullConsumer consumer = TestUtil.buildLMQPullConsumer(liteTopicName + "-consumer", TOPIC, liteTopicName);
            consumer.start();
            CompletableFuture.supplyAsync(() -> {
                pull(consumer, 1);
                return null;
            });
        }
        Thread.sleep(20 * 1000);
        assertThreadEquals();
        RocketMQProducer producer = TestUtil.buildProducer("lmq-test-topic-producer", TOPIC);
        producer.start();
        for (int i = begin; i < end; i++) {
            String liteTopicName = liteTopic + i;
            producer.send(MQMessage.build("msg" + i).addLiteTopic(liteTopicName));
        }
        producer.shutdown();
        while (counter.get() < consumerNum) {
            System.out.println("msg count:" + counter.get());
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }
        assertThreadEquals();
    }

    private void assertThreadEquals() {
        Map<Thread, StackTraceElement[]> allThreads = Thread.getAllStackTraces();
        int count = 0;
        for (Thread t : allThreads.keySet()) {
            if (t.getName().startsWith("Global")) {
                count++;
            }
        }
        Assert.assertTrue(count >= Runtime.getRuntime().availableProcessors());
    }
}