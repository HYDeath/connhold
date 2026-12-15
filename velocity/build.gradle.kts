plugins {
    java
}

group = "io.github.hydeath.connhold"
version = "0.1.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    // 编译基线：Velocity 3.4.0（2026-01），运行目标 3.4.0 – 4.4.x
    compileOnly("com.velocitypowered:velocity-api:3.4.0")
    annotationProcessor("com.velocitypowered:velocity-api:3.4.0")
    // Velocity 3.4 起内置 netty 4.2.x，这里只用于编译
    compileOnly("io.netty:netty-handler:4.2.7.Final")
    compileOnly("io.netty:netty-transport:4.2.7.Final")
    compileOnly("io.netty:netty-buffer:4.2.7.Final")
    compileOnly("io.netty:netty-common:4.2.7.Final")
}

java {
    toolchain {
        // 不强制 toolchain，用本机 JDK 编译，按 Java 21 字节码输出
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(21)
}

tasks.processResources {
    filteringCharset = "UTF-8"
}
