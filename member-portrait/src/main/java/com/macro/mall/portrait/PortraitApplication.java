package com.macro.mall.portrait;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class PortraitApplication {
    public static void main(String[] args) {
        SpringApplication.run(PortraitApplication.class, args);
    }

    @Bean
    ThreadPoolTaskExecutor portraitWorkers() {
        var workers = new ThreadPoolTaskExecutor();
        workers.setCorePoolSize(2);
        workers.setMaxPoolSize(2);
        workers.setQueueCapacity(PortraitJobs.JOBS_PER_ROUND);
        workers.setThreadNamePrefix("portrait-worker-");
        workers.setWaitForTasksToCompleteOnShutdown(true);
        workers.setAwaitTerminationSeconds(10);
        return workers;
    }
}
