# =====================================================================
# ai-cs-platform 运行镜像
#
# 只打包本应用；MySQL / Redis / Kafka / ES 等中间件一律外部引用，
# 不在本镜像里内置，也不在 compose 里重建（避免影响既有线上环境）。
#
# 构建前提：先在宿主执行 `mvn -q clean package -DskipTests` 产出可执行 jar。
# =====================================================================
FROM eclipse-temurin:21-jre

# 时区与容器内行为：日志时间统一按 Asia/Shanghai 输出，避免与业务时间错位
ENV TZ=Asia/Shanghai
ENV JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"

WORKDIR /app

# 只拷 jar，不拷源码与构建产物中间文件，减小镜像体积
COPY target/ai-cs-platform-1.0.0-SNAPSHOT.jar /app/app.jar

# 以非 root 用户运行：容器逃逸时的最小权限原则
RUN groupadd -r aics && useradd -r -g aics aics && chown -R aics:aics /app
USER aics

EXPOSE 7070

# 用 exec 形式启动，保证 SIGTERM 能直达 JVM，优雅停机才生效
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
