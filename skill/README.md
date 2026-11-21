# LiveStream 开发技能

开发前先查看[现行需求规格说明书](../LiveStream-需求规格说明书.md)。技能提供实现、测试和评审方法，项目规则以现行需求为准。

在 Codex 任务里指定下面对应的 `SKILL.md` 路径即可使用。这些技能保存在工作区自定义的 `skill/` 目录，按路径读取。

| 技能 | 使用场景 | 上游快照 |
| --- | --- | --- |
| [java-springboot](java-springboot/SKILL.md) | Spring Boot 模块开发与评审，覆盖 REST 接口、事务、数据访问、定时任务和 Outbox。 | [GitHub Awesome Copilot · f10fdb8](https://github.com/github/awesome-copilot/tree/f10fdb8b2660ce85c98f220b2f1ca24653768a5c/skills/java-springboot) |
| [spring-mvc-testing](spring-mvc-testing/SKILL.md) | 对注册、充值和订单等 HTTP 接口验证请求校验、响应和异常映射。按项目实际 Spring Boot 版本选择测试 API。 | [Spring AI Community · 7e7b331](https://github.com/spring-ai-community/spring-testing-skills/tree/7e7b33174e8b4cf7d756b73d76ec4ebd3f82568c/skills/spring-mvc-testing) |
| [web-design-guidelines](web-design-guidelines/SKILL.md) | 审查直播间、充值和活动页面的键盘操作、焦点、表单反馈及减少动效。评审规则随技能保存。 | [Vercel Labs · 5a37a63](https://github.com/vercel-labs/agent-skills/tree/5a37a6329fbad3666c3207392a6a7c0110e92efb/skills/web-design-guidelines) |
| [playwright](playwright/SKILL.md) | 在真实浏览器中验证直播间切换、充值卡使用和订单流程，记录页面截图。 | [OpenAI · 49f948f](https://github.com/openai/skills/tree/49f948faa9258a0c61caceaf225e179651397431/skills/.curated/playwright) |

在 Windows PowerShell 中可通过 `npx.cmd --package @playwright/cli -- playwright-cli --help` 调用 Playwright CLI。使用 Bash 时，包装脚本在本目录的 `playwright/scripts/playwright_cli.sh`。浏览器验收在 Web 应用可运行后执行。

技能的参考资料与许可随目录保存。Vercel 目录的许可文件来自其打包的 [Web Interface Guidelines 规则快照](https://github.com/vercel-labs/web-interface-guidelines/blob/434b7f91364665f2f733b310ec54809bf8f37937/LICENSE)。
