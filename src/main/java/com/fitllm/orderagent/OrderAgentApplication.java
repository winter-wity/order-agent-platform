package com.fitllm.orderagent;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 项目启动类。
 *
 * @MapperScan 告诉 Spring 去哪个包下面扫描 MyBatis 的 Mapper 接口。
 */
@SpringBootApplication
@MapperScan("com.fitllm.orderagent.mapper")
public class OrderAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrderAgentApplication.class, args);
    }
}
