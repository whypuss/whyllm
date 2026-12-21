# whyllm 开发约定

## Purge 破甲优化：必读前置

**任何涉及 Purge 破甲（检测 / 清稿 / 重试 / 注入层 / 开关）的改动，动手前必须先完整读取
[`docs/WHYPURGE.md`](docs/WHYPURGE.md)。** 该文件是从 `deepseek-ai/deepseek-harness`
（宿主扩展点）与 `kingcharleslzy-ai/dsh-purge`（插件机制）源码提炼的经验核心，
包含注入位置、拒答检测三层、阶梯重试、上下文卫生、重试通道、假成功检测等机制，
以及 whyllm 当前实现的状态对照表和检查清单。

优化步骤（按 WHYPURGE.md 第 4 节执行）：

1. 读 `docs/WHYPURGE.md` 全文，对照第 3 节状态表。
2. 检测规则改动：先给 `tests/TestPurge.java` 加正反例，跑红再改到绿。
3. 重试循环改动：每臂基于干净 baseline、回调传 null、不累积到历史。
4. 清稿改动：不误删正文对白、不残留拒答。
5. 验证：`scripts/test_purge_logic.sh` → `build_apk.sh` → `aapt dump badging` / `apksigner verify`。
6. 回写 `docs/WHYPURGE.md` 第 3 节状态表，再提交/发布。

## 构建

- 依赖准备：`scripts/prepare_build_deps.sh`（自动触发）；本地缓存见 `build_apk.sh` 注释。
- 构建：`ANDROID_HOME=~/Library/Android/sdk bash build_apk.sh [输出.apk]`
- 测试：`bash scripts/test_purge_logic.sh`（纯 JVM，无需模拟器）
- 版本号在 `AndroidManifest.xml` 的 `versionCode` / `versionName`。
- Release 由 `.github/workflows/build-apk.yml` 在 push tag `v*` 时自动构建并发布。
