发版要求
- Android：标题写 # X.Y.Z / YYYY-MM-DD。⚠️ 现在 CHANGELOG 顶部还是 # Unreleased，0.7.4 到 0.7.6 都没有对应段落。下次打 tag 前，要先把 Unreleased 改成版本标题。 推 tag 时会检查，从 tag 手动提交 Maven Central 时也会检查。Release 正文由这一段加上 Maven zip 的接入说明组成。
- gradle 插件：标题写 # X.Y.Z / 日期 (Flashcat Release)，放在 (Datadog Original) 那一行上面。