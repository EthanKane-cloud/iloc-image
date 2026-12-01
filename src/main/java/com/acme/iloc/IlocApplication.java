package com.acme.iloc;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 国际商品图片本地化 Agent 的启动入口。
 *
 * 默认 profile = mock：零 API Key 即可跑通全链路（脚本化模型 + 本地 fixture 图 + 成品落盘）。
 * 切真实百炼：--spring.profiles.active=bailian 并设 ILOC_BAILIAN_API_KEY 环境变量。
 *
 * java.awt / javax.imageio 在服务器无显示器环境下必须 headless，擦除重绘全部走离屏 BufferedImage。
 */
@SpringBootApplication
public class IlocApplication {

    public static void main(String[] args) {
        System.setProperty("java.awt.headless", "true");
        SpringApplication.run(IlocApplication.class, args);
    }
}
