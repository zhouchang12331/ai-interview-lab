# 参与开发

使用 JDK 17+、Maven 3.9+ 和 Docker Compose。依赖启动、演示模式与模型配置见 [README](README.md)。

1. 从最新的 `main` 创建独立分支，例如 `codex/resume-export`。
2. 一次提交只包含一组相关改动，提交说明写明完成了什么。
3. 提交前执行 `mvn verify`。修改前端后执行 `node --check src/main/resources/static/app.js`，并在本机验证受影响的流程。
4. 发起 Pull Request，说明改动、验证方式及数据库迁移情况。通过 CI 后合并到 `main`。

发布时更新 [CHANGELOG](CHANGELOG.md)，通过形如 `v0.1.0` 的 Git 标签记录对应提交。向已发布版本追加 Flyway 迁移文件时使用新的版本号，保留已经发布的迁移。

测试资料和截图请使用虚构简历或公开示例。模型配置写入本地 `.env`，仓库只提供 `.env.example`。
