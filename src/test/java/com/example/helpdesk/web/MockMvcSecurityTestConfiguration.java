package com.example.helpdesk.web;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;

@TestConfiguration(proxyBeanMethods = false)
class MockMvcSecurityTestConfiguration {

    @Bean
    MockMvcBuilderCustomizer springSecurityMockMvcBuilderCustomizer() {
        return builder -> builder.apply(SecurityMockMvcConfigurers.springSecurity());
    }
}
