package com.hmdp.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

@Configuration
public class ThreadPoolConfig {

    /**
     * 缓存重建线程池。
     * <p>
     * 不用 Executors.newFixedThreadPool：它用的是无界队列，任务堆积时可能 OOM，
     * 线程也没有名字、应用关闭时不会等任务跑完。
     */
    @Bean("cacheRebuildExecutor")
    public ThreadPoolTaskExecutor cacheRebuildExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

        // 常驻线程数：平时处理异步重建
        executor.setCorePoolSize(5);

        // 最大线程数：突发重建时临时扩容
        executor.setMaxPoolSize(10);

        // 有界队列：池满后任务在这里排队，超过容量就拒绝，避免无界堆积
        executor.setQueueCapacity(100);

        // 线程命名：日志和线程栈里能直接看出是缓存重建线程
        executor.setThreadNamePrefix("cache-rebuild-");

        // 队列也满时让提交任务的线程自己执行，保证重建任务不丢，代价是那一次请求变慢
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());

        // 优雅停机：应用关闭时等待正在执行的重建任务完成
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);

        return executor;
    }
}
