package com.aiassistant.tasks;

import com.aiassistant.contracts.agent.Agent;
import com.aiassistant.contracts.agent.AgentResult;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("task-demo")
class TaskDemoConfig {
    @Bean
    @Primary
    Agent demoAgent() {
        return request -> new AgentResult("Demo: " + request.getText(), 1);
    }
}
