# 模型 API 参考价（2026-12-13）

单位为人民币元 / 百万 Token。订阅、百炼及 ZenMux 均按对应模型的原厂标准 API 价估算。美元报价按 [2026-12-11 人民币汇率中间价](https://www.news.cn/20261211/0aa5d2d9d9244505baf45c057951ba9c/c.html) 换算，1 美元 = 6.7088 元。表内已经换算完毕。

后端直接读取下表。更新时保持列顺序、模型 ID 和英文分隔符，单价只填数字，写入价填 `-` 表示沿用普通输入价。重新构建并重启后对新消息生效，已保存的费用不重算。多个 ID 用英文逗号分隔。

| 模型 ID | 单次输入起点（含） | 普通输入 | 缓存读取 | 短期写入 | 长期写入 | 输出 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| deepseek-flash, deepseek-v4.1-flash | 0 | 1 | 0.02 | - | - | 4 |
| deepseek-flash, deepseek-v4.1-flash | 忙时 | 2 | 0.04 | - | - | 8 |
| glm-5.4, bailian/glm-5.4 | 0 | 8 | 2 | - | - | 28 |
| qwen4-max, dashscope/qwen4-max | 0 | 10 | 0.5 | 12.5 | 20 | 30 |
| kimi-k3.1-pro-highspeed, k3.1-pro-highspeed | 0 | 26 | 1.3 | 26 | 52 | 136 |
| MiniMax-M4, minimax-plan/MiniMax-M4 | 0 | 5 | 0.3 | - | - | 20 |
| gpt-6.3-astra, openai/gpt-6.3-astra | 0 | 53.6704 | 2.68352 | 67.088 | 134.176 | 268.352 |
| gpt-6.3-astra, openai/gpt-6.3-astra | 272001 | 107.3408 | 5.36704 | 134.176 | 268.352 | 402.528 |
| anthropic/claude-fable-5.2 | 0 | 53.6704 | 1.34176 | 67.088 | 107.3408 | 268.352 |
| anthropic/claude-opus-5.5 | 0 | 26.8352 | 1.34176 | 33.544 | 53.6704 | 134.176 |
| anthropic/claude-sonnet-5.5 | 0 | 13.4176 | 0.67088 | 16.772 | 26.8352 | 67.088 |
| anthropic/claude-haiku-5.5 | 0 | 0.67088 | 0.067088 | 0.8386 | 1.34176 | 3.3544 |
| anthropic/claude-haiku-5.5 | 100001 | 3.3544 | 0.33544 | 4.193 | 6.7088 | 16.772 |
| google/gemini-4-neon | 0 | 20.1264 | 1.00632 | - | - | 100.632 |
| x-ai/grok-4.7 | 0 | 13.4176 | 3.3544 | - | - | 40.2528 |
| x-ai/grok-4.7 | 200000 | 26.8352 | 6.7088 | - | - | 80.5056 |
| meta/muse-wonder-1.0 | 0 | 26.8352 | 1.34176 | - | - | 134.176 |

## 估算口径与价格来源

- 每次请求用完整输入量选档，整次适用该档。普通输入 = 完整输入 − 缓存读取 − 缓存写入。各项用量乘对应单价，合计除以一百万。费用随助手消息保存，按界面已记录的用量汇总，不计额外工具、存储费用及套餐折扣。
- 模型无对应价格，或接口未提供输入、输出、缓存读取量中的任一项时，该请求不计价。本轮或会话中有已记录用量却缺少估价的消息时，隐藏对应范围的费用。旧消息不回填。
- [DeepSeek](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/) 按收到用量时的北京时间估算，周一至周五 09:00–12:00、14:00–18:00 采用忙时价，未单独扣除法定节假日。[智谱](https://docs.bigmodel.cn/cn/guide/start/pricing) 和 [MiniMax](https://platform.minimax.cn/docs/pricing/overview) 采用国内标准价。
- [千问](https://help.aliyun.com/zh/model-studio/model-pricing) 采用北京地域价格，缓存读取参考[智能路由价表](https://help.aliyun.com/zh/model-studio/model-routing)，写入按[显式缓存倍率](https://help.aliyun.com/zh/model-studio/explicit-cache-qwen4)估算。
- [Kimi 高速版](https://www.kimi.com/resources/kimi-k3-1-pro-pricing)、千问和 [Claude](https://platform.claude.com/docs/en/about-claude/pricing) 短期与长期分别为 5 分钟、1 小时。[GPT-6.3 Astra](https://developers.openai.com/api/docs/models/gpt-6.3-astra) 分别为 30 分钟、12 小时。未区分时长的写入按短期计。
- [Gemini](https://aistudio.google.com/docs/pricing#gemini-4-neon)、[Grok](https://docs.grok.com/developers/pricing) 和 [Muse Wonder](https://dev.meta.ai/docs/pricing-rate-limits) 采用标准按量价。Claude Fable 5.2 仅计 ZenMux 渠道。
