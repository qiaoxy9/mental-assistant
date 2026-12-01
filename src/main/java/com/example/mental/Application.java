package com.example.mental;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
/** 本地默认仅监听回环地址；上线前应接入认证、授权与加密存储。 */
@SpringBootApplication
public class Application {
 public static void main(String[] args) { SpringApplication.run(Application.class,args); }
}

