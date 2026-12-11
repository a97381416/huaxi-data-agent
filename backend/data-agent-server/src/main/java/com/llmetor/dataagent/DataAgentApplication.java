package com.llmetor.dataagent;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 数据分析智能体业务后端入口。
 */
@SpringBootApplication
@EnableScheduling // 定时任务开启（2026-12-07 预审链路填报测试需要，含预审轮询等全部 8 个任务）
@MapperScan({"com.llmetor.dataagent.sys.mapper", "com.llmetor.dataagent.dataagent.file",
        "com.llmetor.dataagent.dataagent.skill.mapper", "com.llmetor.dataagent.dataagent.mcp.mapper",
        "com.llmetor.dataagent.dataagent.model.mapper"})
public class DataAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(DataAgentApplication.class, args);
    }
}
