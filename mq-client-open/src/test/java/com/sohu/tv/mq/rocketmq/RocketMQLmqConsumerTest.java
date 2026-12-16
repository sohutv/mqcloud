package com.sohu.tv.mq.rocketmq;

import com.sohu.index.tv.mq.common.ConsumerCallback;
import com.sohu.index.tv.mq.common.MQMessage;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static com.sohu.tv.mq.rocketmq.LmqProducerTest.LMQ_TOPIC1;
import static com.sohu.tv.mq.rocketmq.LmqProducerTest.TOPIC;

public class RocketMQLmqConsumerTest {

    private AtomicLong counter = new AtomicLong();

    private RocketMQLmqConsumer consumer;

    @Before
    public void init() {
        consumer = TestUtil.buildLMQConsumer("clusterConsumer", TOPIC, LMQ_TOPIC1);
    }

    @Test
    public void test() throws InterruptedException {
        consumer.setConsumerCallback((ConsumerCallback<String, MessageExt>) (t, k) -> {
            counter.incrementAndGet();
        });
        consumer.start();
        while (true) {
            System.out.println(counter.get());
            Thread.sleep(3000);
        }
    }

    @Test
    public void testRetry() throws InterruptedException {
        AtomicLong curTime = new AtomicLong(System.currentTimeMillis());
        consumer.setConsumerCallback((ConsumerCallback<String, MessageExt>) (t, k) -> {
            if (t.equals("msg0")) {
                counter.incrementAndGet();
                System.out.println("consume msg:" + t + " times:" + counter.get() + " after:" + (System.currentTimeMillis() - curTime.get()) + "ms");
                curTime.set(System.currentTimeMillis());
                throw new RuntimeException("consume failed");
            }
        });
        consumer.start();
        while (true) {
            System.out.println(counter.get());
            Thread.sleep(3000);
        }
    }

    @Test
    public void testMultiConsumer() throws InterruptedException {
        String liteTopic = "lmq-push-";
        List<RocketMQLmqConsumer> consumers = new ArrayList<>();
        int consumerNum = 100;
        int begin = 0;
        int end = begin + consumerNum;
        for (int i = begin; i < end; i++) {
            String liteTopicName = liteTopic + i;
            RocketMQLmqConsumer consumer = TestUtil.buildLMQConsumer(liteTopicName + "-consumer", TOPIC, liteTopicName);
            consumer.setConsumerCallback((ConsumerCallback<String, MessageExt>) (t, k) -> counter.incrementAndGet());
            consumer.start();
            consumers.add(consumer);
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
        for (RocketMQLmqConsumer consumer : consumers) {
            consumer.shutdown();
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
        Assert.assertTrue(count >= Runtime.getRuntime().availableProcessors() * 2);
    }

    @After
    public void clean() {
        consumer.shutdown();
    }
}
