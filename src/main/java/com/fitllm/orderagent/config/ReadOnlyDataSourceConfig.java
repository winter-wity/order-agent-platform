package com.fitllm.orderagent.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 问数专用最小权限只读数据源配置（V4 银行级纵深防御）。
 *
 * 与应用主 DataSource 物理分离：
 * 1. 使用独立的 Hikari 连接池与最小权限数据库账号（nl2sql_reader）；
 * 2. 连接池开启 readOnly=true，并且即使应用层 AST 守卫被绕过，
 *    数据库内核本身也会拒绝任何写操作或非白名单表（如 ai_tool_call_log）访问！
 */
@Configuration
public class ReadOnlyDataSourceConfig {

    private HikariDataSource readOnlyPool;

    @Bean(name = "nl2sqlReadOnlyJdbcTemplate")
    public JdbcTemplate nl2sqlReadOnlyJdbcTemplate(
            @Value("${spring.readonly-datasource.url}") String url,
            @Value("${spring.readonly-datasource.driver-class-name}") String driverClassName,
            @Value("${spring.readonly-datasource.username}") String username,
            @Value("${spring.readonly-datasource.password:}") String password,
            @Value("${ai.sql-guard.query-timeout-seconds:3}") int timeoutSeconds) {

        HikariConfig config = new HikariConfig();
        config.setPoolName("Nl2SqlReadOnlyPool");
        config.setJdbcUrl(url);
        config.setDriverClassName(driverClassName);
        config.setUsername(username);
        config.setPassword(password);
        config.setReadOnly(true);
        config.setMaximumPoolSize(5);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3000);
        // 懒初始化连接，确保主数据源先完成 schema-h2.sql 建表与 CREATE USER / GRANT SELECT
        config.setInitializationFailTimeout(-1);

        this.readOnlyPool = new HikariDataSource(config);

        JdbcTemplate jdbcTemplate = new JdbcTemplate(this.readOnlyPool);
        jdbcTemplate.setQueryTimeout(timeoutSeconds);
        jdbcTemplate.setMaxRows(100);
        return jdbcTemplate;
    }

    @PreDestroy
    public void closeReadOnlyPool() {
        if (this.readOnlyPool != null && !this.readOnlyPool.isClosed()) {
            this.readOnlyPool.close();
        }
    }
}
