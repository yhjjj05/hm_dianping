# 黑马点评（hm-dianping）

基于 Spring Boot + Redis + MySQL 的本地生活点评平台，包含商户查询缓存、优惠券秒杀、达人探店、点赞关注与好友关注等模块。前端为 nginx 托管的静态页面。

## 技术栈

- Spring Boot 2.3.12 + MyBatis-Plus 3.4.3
- MySQL 5.7 / Redis 6（Lettuce 连接池）
- nginx 反向代理 + 静态资源

## 端口

| 服务 | 端口 |
| --- | --- |
| 前端（nginx） | 8080 |
| 后端（Spring Boot） | 8081 |
| MySQL | 3306 |
| Redis | 6379 |

## 本地运行

1. 导入数据库脚本 `src/main/resources/db/hmdp.sql`，库名 `hmdp`。
2. 在 `src/main/resources/` 下新建 `application-dev.yaml`（该文件已被 `.gitignore` 排除），填入本机连接信息：

   ```yaml
   spring:
     datasource:
       driver-class-name: com.mysql.jdbc.Driver
       url: jdbc:mysql://127.0.0.1:3306/hmdp?useSSL=false&serverTimezone=UTC
       username: 你的用户名
       password: 你的密码
     redis:
       host: 你的 Redis 地址
       port: 6379
   ```

3. 启动后端：`mvn spring-boot:run`，默认 profile 为 `dev`。
4. 启动 nginx（`listen 8080`，`/api` 反向代理到 `127.0.0.1:8081`），浏览器访问 <http://localhost:8080>。

## 目录结构

```
src/main/java/com/hmdp
├── config        配置类（MVC、MyBatis、全局异常）
├── controller    接口层
├── service       业务逻辑与实现
├── mapper        数据访问层
├── entity        数据库实体
├── dto           传输对象
└── utils         拦截器、常量、工具类
src/main/resources
├── application.yaml        公共配置（提交）
├── application-dev.yaml    本地连接信息（不提交）
├── db/hmdp.sql             建表与初始数据
└── mapper/                 MyBatis XML
```

## 环境要求

- JDK 17（Language level 设为 8，Spring Framework 5.2 内置 ASM 只支持到 Java 13 字节码）
- Maven 3.6+
