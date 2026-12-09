package com.sohu.tv.mq.cloud.service;

import com.sohu.tv.mq.cloud.util.MQCloudConfigHelper;
import com.sohu.tv.mq.cloud.util.MQCloudConfigHelper.MQCloudConfigEvent;
import com.sohu.tv.mq.cloud.util.MQCloudIdStrategy;
import com.sohu.tv.mq.cloud.util.MessageTypeClassLoader;
import com.sohu.tv.mq.serializable.DefaultMessageSerializer;
import com.sohu.tv.mq.serializable.MessageSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

@Service
public class ProtostuffMessageDecodeService {
    private Logger logger = LoggerFactory.getLogger(this.getClass());

    private MessageSerializer<Object> messageSerializer = new DefaultMessageSerializer<>();

    private volatile MessageTypeClassLoader messageTypeClassLoader;

    @Autowired
    private MQCloudConfigHelper mqCloudConfigHelper;

    public Object decode(byte[] bytes, String topic) {
        ClassLoader originalClassLoader = null;
        // 特定类型使用自定义的classloader
        if (mqCloudConfigHelper.getClassList() != null &&
                mqCloudConfigHelper.getClassList().contains(topic)) {
            originalClassLoader = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(messageTypeClassLoader);
        }
        try {
            Object decodedBody = messageSerializer.deserialize(bytes);
            if (decodedBody != null) {
                return decodedBody;
            }
        } catch (Exception e) {
            logger.debug("deserialize topic:{} message err:{}", topic, e.getMessage());
        } finally {
            if (originalClassLoader != null) {
                Thread.currentThread().setContextClassLoader(originalClassLoader);
            }
        }
        return bytes;
    }

    /**
     * 配置改变
     */
    @EventListener
    public void configChange(MQCloudConfigEvent mqCloudConfigEvent) {
        if (mqCloudConfigHelper.getMessageTypeLocation() == null) {
            return;
        }
        if (messageTypeClassLoader == null) {
            initMessageTypeClassLoader(false);
            return;
        }
        if (mqCloudConfigHelper.getMessageTypeLocation().equals(messageTypeClassLoader.getMessageTypeLocation())) {
            return;
        }
        logger.info("messageTypeLocation changed from {} to {}", messageTypeClassLoader.getMessageTypeLocation(),
                mqCloudConfigHelper.getMessageTypeLocation());
        initMessageTypeClassLoader(true);
    }

    private void initMessageTypeClassLoader(boolean clearCache) {
        MessageTypeClassLoader tmp = messageTypeClassLoader;
        boolean initOK = true;
        try {
            messageTypeClassLoader = new MessageTypeClassLoader(mqCloudConfigHelper.getMessageTypeLocation());
        } catch (Exception e) {
            logger.error("init {}", mqCloudConfigHelper.getMessageTypeLocation(), e);
            initOK = false;
        }
        if (initOK && clearCache) {
            for (String className : tmp.getClassNameUrlMap().keySet()) {
                Object result = MQCloudIdStrategy.removeSchema(className);
                if (result != null) {
                    logger.info("clear class cache {}", className);
                }
            }
        }
    }
}
