# testing 包蓝图

人工维护的唯一源头。产物由生成器依据本蓝图产出，重建时保留 `<!-- pack:keep -->` 人工修订。

## 领域范围

- 目标用户场景：为现有功能补测试、修失败/偶发用例、排查测试环境问题、写 E2E 脚本。
- 典型输入：失败日志、覆盖率目标、功能描述。
- 不在范围内：纯手工测试文档编写、考试测评类生活语义。

## 必须复用的工具与技能

- 工具：read_file、edit_file、write_file、search_code、exec、spawn。
- 全局技能：无硬依赖，按项目框架（JUnit/pytest/Playwright）使用现有工具。

## 外部依赖

- 按目标项目：mvn/gradle/npm/pytest 等，缺失时如实报告安装方式，不空转。
- 浏览器 E2E 需项目已配置 Playwright 或同等设施；未配置则报告，不自行拉起。

## 质量标准要点

- 先失败后修复；断言精确；环境隔离（临时目录、不碰 user.home、不共享输出目录）。
- 不稳定用例区分新回归与既有偶发，不做削弱断言式修复。
- E2E 用稳定选择器与条件等待。

## 触发词种子

- zh：写测试、补测试、跑用例、测试挂了、偶发失败、单测、覆盖率、回归测试、E2E。
- en：pytest、playwright、flaky test、coverage、unit test。
- patterns：*Test.java / *_test.py / *.spec.ts 等测试文件名、mvn/npm test 命令、框架名。
- negative：体检、考试、驾考、心理测试、试卷等生活语义。

## 评测用例种子

- 正例：修偶发失败用例；给新功能补单测；Playwright 脚本选择器失效排查。
- 反例：心理测试、体检报告、驾考咨询。
