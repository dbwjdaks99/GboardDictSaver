# Gboard 词库保存（LSPosed 模块）

Gboard 会把新学的词先放在内存里，过一段时间（实测约一天）才写进
`/data/data/com.google.android.inputmethod.latin/files/user_dict_3_3`。
这期间 Gboard 被强杀或手机重启，新词就丢了。

本模块 hook Gboard 进程，在键盘收起时调用它自己的落盘逻辑
（反编译可见：`Delight5Facilitator` 里名为 `FlushUserHistory` 的 Runnable
→ `Decoder.flushPersonalizedDataToDisk()`），带 5 分钟冷却。

## 安装

1. 下载 Actions 里产出的 `app-debug.apk`
2. 安装后在 LSPosed / NoActive 里启用本模块
3. **作用域只勾 `com.google.android.inputmethod.latin`（Gboard）**
4. 强制停止 Gboard 后重新调出键盘

## 验证

```bash
su -c "stat -c '%y %s' /data/data/com.google.android.inputmethod.latin/files/user_dict_3_3"
```

打几个新词 → 收起键盘 → 等几秒再看上面的 mtime，应该立刻更新。
日志在 LSPosed 的模块日志里，标签 `GDictSaver`。

## 已知限制

- 依赖 Gboard 内部实现，Gboard 大版本更新后可能失效（日志会显示
  `Delight5Facilitator not found` 或 `flush task missing`）
- 只在 Gboard 主进程生效，不处理输入法外的高通/其他进程
- 不备份文件本身；需要备份请配合 `service.d` 脚本
