package com.sohu.tv.mq.cloud.conf;


import freemarker.ext.jakarta.servlet.HttpRequestParametersHashModel;
import freemarker.template.SimpleHash;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.view.freemarker.FreeMarkerView;
import org.springframework.web.servlet.view.freemarker.FreeMarkerViewResolver;

import java.util.Map;

@Configuration
public class FreeMarkerCompatConfig {

    public static class LegacyFreeMarkerView extends FreeMarkerView {
        @Override
        protected SimpleHash buildTemplateModel(
                Map<String, Object> model,
                HttpServletRequest request,
                HttpServletResponse response) {

            SimpleHash templateModel =
                    super.buildTemplateModel(model, request, response);

            templateModel.put("RequestParameters",
                    new HttpRequestParametersHashModel(request));

            return templateModel;
        }
    }

    @Bean
    public static BeanPostProcessor freeMarkerViewResolverPostProcessor() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(
                    Object bean, String beanName) {
                if (bean instanceof FreeMarkerViewResolver resolver) {
                    resolver.setViewClass(LegacyFreeMarkerView.class);
                }
                return bean;
            }
        };
    }
}