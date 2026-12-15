# auth 模块 · 认证、账号状态与跨模块的志愿者查询

> 代码：`volunteerplatform-backend/hengde-volunteer-auth/`。本页由根 `CLAUDE.md` 的「已完成」表下沉而来（2026-10-17）；
> 上半部分是**现行要点**，下半部分是按批次的原始记录（为什么这样做、撞过什么）。两者冲突时以上半部分与代码为准，并顺手修正下半部分。

## 职责

志愿者 / 后台 / 企业三套登录态，实名核验，志愿者 PII 加解密与只读查询（`VolunteerQueryService`），处置表与闸门（`volunteer_sanction`），通知短信统一入口，注销冷静期。

## 现行要点

- 后台密码登录按用户名仅读编号、密码和状态，更新登录时间不回写账号快照。志愿者按手机号登录与找回密码只查凭据、状态、注册和注销时点，改密只更新密码及自动填充的更新时间。验证码、失败锁定、BCrypt 参数和冷静期规则不变。

- 三套 StpLogic：志愿者 `StpUtil`、后台 `StpAdminUtil`、企业 `StpEnterpriseUtil`，token 互不通用。
- 「登录成功」≠「账号可用」：禁用账号能登录，但只能看奖惩、提申诉（`BannedAccountGate`）；**禁用态绝不能 logout**，注销那一支才登出。
- 手机号、身份证 AES-GCM 密文 + HMAC 哈希；日志不打明文。任何新的「按手机号找人 / 查重」先调 `VolunteerDeactivationService.releasePhoneIfDue`。
- 处置「是否生效」按时间现算；闸门要父行锁 + 当前读两样；能力域的蕴含关系只在 `SanctionScope.implying`；加能力域要同时改 `assertKnown` 的上界。
- 通知短信：事务提交后才发、失败不影响业务、`SmsDispatcher` 必须是独立 bean；收件人口径只在 `listNotifiablePhones`（已注销不发、禁用照发）。
- 订阅偏好（`NotifyTopic`）：**以协会答复为准**（协会决策 XH21）——不可关的是奖惩与违规、分队 / 小组 / 管理团队申请结果、其他；可关的是报名、活动提醒、**活动取消**、积分、投诉答复。
- 注销（协会答复五 乙-4）：申请即登出；7 天冷静期内任何一种登录都撤销注销（`LoginVO.deactivationCancelled`）；到期在请求闸门、登录、按手机号查找时当场落定。
- 实名核验返回码分流：服务侧故障 / 额度用尽抛「服务暂不可用」，不能当成核验失败。

## 按批次的记录

**2026-12-15 · 接口补测与耗时优化**　缩减 AdminAuthService 与 VolunteerAuthService 的读写字段。密码校验耗时较长，写回整行还可能覆盖期间发生的账号变更。继续逐次校验原密码或对应场景的短信码，不复用历史认证结果。

**已完成**：志愿者端（微信登录/发注册验证码/实名注册/企业微信群校验/退出，默认 `StpUtil`，loginId=`volunteer.id`；

**手机号体系登录（V20）**——账号=手机号：`POST /v/auth/login/sms`[手机号+验证码登录，scene=login，**陌生号自动建游客账号**：openid 合成 `p:`+phoneHash 前 62 位满足 NOT NULL UNIQUE≤64，建号竞态靠 `uk_phone_hash` 唯一索引+`DuplicateKeyException` 回查兜底（auth 无 Redisson 不用分布式锁）]、`POST /v/auth/login/password`[手机号+密码登录，BCrypt，接 `LoginProtectionService` 防爆破（志愿者独立前缀、key 用 phoneHash）]、`PUT /v/auth/password`[设/改密，需登录，首次原密码可空、已有须校验]、`PUT /v/auth/password/reset`[忘记密码，scene=volunteer-password-reset]；`volunteer` 加 `password` 列（V20，无重复建 uk_phone_hash）；`SmsScene` 加 `LOGIN`/`VOLUNTEER_PASSWORD_RESET`，`sendSmsCode` 按 {register,login,volunteer-password-reset,change-phone} 白名单发码；`register` 落库前显式查 phoneHash 防串号；**注册手机号锁定=登录手机号（方案A）**——已绑手机号的账号（手机号验证码登录建号）注册手机号须与登录号一致[不一致拒]，且登录时已验过该号故**注册不再重复发 REGISTER 验证码**（`phoneAlreadyVerified` 跳过校验），小程序注册页手机号置灰带出不可改、隐藏验证码行；微信登录等未绑手机号账号仍走 REGISTER 验证码绑定；不存在游客号与实名号并存——游客→志愿者同账号原地升级（需求 R49「切换账号」指志愿者/管理团队/企业**角色身份**切换，非游客↔实名）；注册 `politicalStatus`/`grade` 入参是 Integer code 非中文 label（小程序按 picker 下标+1 映射后提交，否则 Jackson 反序列化 400）；登录均拒 status≠NORMAL，失败文案不泄露存在性；微信端点保留但小程序默认改走手机号体系（同人双身份不合并，已知限制）；**开发登录** `POST /v/auth/login/dev`——`AuthProperties.devLoginEnabled` 开关[默认 false、dev profile 置 true、生产由 `ProductionConfigGuard` fail-fast 拒绝]，跳过微信 code 换 openid，按 `key` 找/建志愿者[openid=`dev:{key}`]发 token，`registered=true` 直接造已实名身份供前端联调）；**协议阅读+手写签名**（`GET /v/auth/agreement` 公开返回协议正文+版本[`AuthProperties.agreementVersion/Text` 可配]；`RegisterDTO.signatureUrl` 注册必填[`@NotBlank`]存 `volunteer.signature_url`；注册时把服务端当前协议版本写 `signed_agreement_version` 留痕，V17）；管理端（账号登录/找回密码，`StpAdminUtil` 独立 `StpLogic`，与志愿者端隔离；**登录防爆破** `LoginProtectionService`——账号维度连续失败 `loginMaxFailures` 次锁 `loginLockSeconds`[默认 5 次/15 分钟，达上限重置满时长，成功清零]+IP 维度喷洒上限 `loginIpMaxFailures`[成功不清、窗口自然过期]，Redis INCR 计数，禁用账号不计失败；测试 `AdminLoginProtectionTest`/`VerifyCodeProtectionTest` 在 auth 跑[common 无测试启动类]，MySQL+Redis 双容器）；**实名核验（腾讯云，2026-07-28 由「框架预留」落为真实实现并实测通过）**：`RealNameServiceImpl` 调 `faceid` 的 `IdCardVerification`（v2018-03-01，依赖按产品拆分的 `tencentcloud-sdk-java-faceid`、非 all-in-one；客户端懒加载复用，仿 `SmsServiceImpl`），`AuthProperties` 加 `realnameSecretId/realnameSecretKey`（**腾讯云 CAM 账号级密钥，与火山 AK/SK 无关不可复用**；`ProductionConfigGuard` 对「开启但密钥为空」fail-fast）。**返回码分流是关键设计**：`0`→true；`-1`(姓名与身份证不一致)/`-2`/`-3`/`-5`→false；`-4`(证书库故障)/`-6`(权威系统维护)/`-7`(当日额度用尽)与未知码→**抛 `BusinessException`「服务暂不可用」而非 false**——这三种是服务侧/额度问题，混作 false 会让用户看到「实名认证失败，请核对身份信息」从而怀疑自己的身份证号（密钥填错那几轮恰好验证了这条设计的价值）；调用前 `IdcardUtil.isValidCard` 本地先拦格式非法号，不产生计费；日志只记姓名+requestId、**不打身份证号**（库里是密文存储，日志打明文等于绕过加密）。志愿者 PII（身份证/手机号）AES-GCM 密文 + HMAC 哈希列；`VolunteerQueryService` 跨模块只读出参（`VolunteerProfileView` 资格档案、`VolunteerDisplayView` 展示信息含解密手机号、`listNamesByIds` 只取姓名不解密手机号[公开展示如活动留言用]、`findForBackfill` 按身份证/手机号 HMAC 精确匹配唯一志愿者[活动补录定位，命中多人或姓名不符拒、身份证+手机号同传须命中同一人，回 `VolunteerBackfillView` 不含 PII]、`isManager` 管理团队判定）；`VolunteerAdminService`（管理端写，与只读 query 分开：`setManagerFlag(id,flag,operatorId)` 设/取消「管理团队」标记——flag 硬校验仅 0/1[非法抛异常不静默取消]、设为 1 要求已实名、取消 0 放行[可清游客脏标记]、幂等、落 `manager_flag_by`/`time` 审计；鉴权由 organization 控制器负责）

**V32（第 5 批）新增处置措施 `volunteer_sanction`**（`SanctionService` 写 / `SanctionQueryService` 只读闸门）：能力域 1限制参加活动 / 2限制发布社区 / 3拒绝使用本程序，可带期限。**为什么落在 auth 而不是 honor**：处置是账号能力状态（与 `volunteer.status` 同性质），而闸门必须挂在 activity / publicity 的业务入口上——放 honor 会让那两个模块反向依赖 honor 而**成环**；auth 是三者都已依赖的模块。**「是否生效」永远按时间现算**（`status=1 AND effective_time<=NOW() AND (expire_time IS NULL OR expire_time>NOW())`），不靠定时任务改状态位——漏跑一次处罚就会超期继续生效，而「到期即恢复」是对志愿者的承诺。`SanctionScope.ALL` **蕴含所有能力域**，否则「拒绝使用」反而比「限制参加活动」管得少；报错必须带解除时间，且取「管得最久」那条时**要把 `expire_time IS NULL` 排在最前**——NULL 是不设期限即最重，而 MySQL 的 `ORDER BY ... DESC` 把 NULL 排在最后，直接 `orderByDesc` 会把永久处置报成「至 X 自动解除」，正好说反。

**订阅通知偏好（V4 个人中心补全批，V66 `volunteer_notify_pref`）**：`NotifyTopic` 把**每条短信模板恰好归到一个话题**（`NotifyPreferenceTest` 用反射钉住——新加模板不归类就红，没归类的一律按不可关闭处理），**奖惩与违规、活动取消、其他（未开发功能的模板）不可关闭**（⚠️ 2026-10-17 按协会口径改了两处：分队 / 小组 / 管理团队申请结果 `ORGANIZATION` 当初误标为可关，与协会 9/16 回执四 乙-1「组织类、申请类不可关」冲突，改为不可关；活动取消当初定为不可关、比协会「活动类可以关」更严，需方拍板「按照协会的说法来」，改为可关）；`NotifyPreferenceService` 只存和默认（全开）不同的行（`INSERT … ON DUPLICATE KEY UPDATE`），`optedOut` 对不可关闭的话题恒返回空集（库里存了关闭也不生效）；**过滤只在 `SmsNotifyService.notifyVolunteers` 取号码前做一次**，业务调用方不判断。只管短信，站内提示照常留存。另有只读的 `AdminQueryService`（V4 投诉建议批：后台账号的部门、启用部门列表、姓名）。**通知类短信统一入口 `SmsNotifyService`（+ `SmsDispatcher`）**：业务侧只写一行「通知谁、用哪条模板、填什么值」，号码解密、模板解析、事务时机、异步派发、失败处理五件事收在这里。**放 auth** 是因为手机号是密文、解密要 `CryptoUtil`，而 activity/organization/honor 本来就都依赖 auth，不产生新方向也不成环。**三条不可动摇的口径**：① **必须等事务提交后才发**（`TransactionSynchronizationManager` 的 `afterCommit`）——短信撤不回而业务还会回滚，在事务内直接发会让志愿者手里躺着一条「您的报名已通过审核」而库里什么都没变；这与站内提示**刻意同事务**不矛盾：站内记录能跟着回滚一起消失，判据是**能不能撤回**。② **通知失败绝不影响业务**（模板没配/没手机号/火山拒收一律记日志返回），代价是参数写错在线上只留一行 ERROR，所以**用例必须真的断言短信内容**，只断言「审核成功」看不出来。③ **`SmsDispatcher` 必须是独立 bean**——`@Async` 与 `@Transactional` 一样靠代理，自调用静默失效（`CertificateAutoCreateListener` 记过同一课）；领域模块测试上下文没有 `@EnableAsync`，那里它同步执行、正好可断言。逐号发不拼多号码：拼一串时一个非法号会让整批被拒且分不清是谁。**收件人口径收在 `VolunteerQueryService.listNotifiablePhones`**（属账号状态语义，归 auth 一处说了算，不让 activity/honor 各自判断——散开就会有人漏掉且没有征兆）：**已注销不发**（注销＝要求停止打扰）、**禁用照发**（协会给禁用账号开的「只能看奖惩、提申诉」小口子，起点正是那条通知，挡掉等于把口子关上）；⚠️ 注销那条**已由协会 2026-09-16 确认**（注销＝退出协会，之后发什么都是打扰；见《协会待确认清单》回执四），不再是推论。
