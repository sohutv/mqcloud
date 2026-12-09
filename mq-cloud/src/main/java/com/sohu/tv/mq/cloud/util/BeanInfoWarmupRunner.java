package com.sohu.tv.mq.cloud.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.Order;
import org.springframework.core.type.filter.RegexPatternTypeFilter;
import org.springframework.stereotype.Component;

import java.beans.Introspector;
import java.util.regex.Pattern;

@Order(1)
@Component
public class BeanInfoWarmupRunner implements ApplicationRunner {
    private final Logger logger = LoggerFactory.getLogger(getClass());

    @Override
    public void run(ApplicationArguments args) throws Exception {
        warm();
    }

    public void warm() {
        warm("com.sohu.tv.mq.cloud.bo", "com.sohu.tv.mq.cloud.web.vo");
    }

    public void warm(String... basePackages) {
        long start = System.currentTimeMillis();
        logger.info("start warm bean info for packages:{}", String.join(",", basePackages));
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        // 匹配所有 class
        scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(".*")));
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        for (String basePackage : basePackages) {
            for (BeanDefinition bd : scanner.findCandidateComponents(basePackage)) {
                String className = bd.getBeanClassName();
                if (className == null) {
                    continue;
                }
                try {
                    Class<?> clazz = Class.forName(className, false, classLoader);
                    Introspector.getBeanInfo(clazz);
                } catch (Throwable e) {
                    // 忽略即可
                }
            }
        }
        logger.info("finish warm bean info cost:{}ms", System.currentTimeMillis() - start);
    }
}