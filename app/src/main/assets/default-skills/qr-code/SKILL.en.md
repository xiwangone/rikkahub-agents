---
name: qr-code
description: Generate a 512x512 QR code PNG for a given address and return it as a base64-encoded image. Works fully offline.
compatibility: js
auto_load: false
---

# 操作说明

你必须用以下精确参数调用 `run_js` 工具：

- skill_name: `qr-code`
- script: `scripts/index.html`
- data: 一个包含以下字段的 JSON 字符串：
  - url: 字符串 - 要生成二维码的地址

## 来源

基于 [google-ai-edge/gallery] 改写(https://github.com/google-ai-edge/gallery)，Apache-2.0 许可。原始版权归 Google LLC 所有。
