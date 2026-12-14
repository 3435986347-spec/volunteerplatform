# user 模块 · 志愿者管理与个人中心

> 代码：`volunteerplatform-backend/hengde-volunteer-user/`。本页由根 `CLAUDE.md` 的「已完成」表下沉而来（2026-10-17）；
> 上半部分是**现行要点**，下半部分是按批次的原始记录（为什么这样做、撞过什么）。两者冲突时以上半部分与代码为准，并顺手修正下半部分。

## 职责

后台志愿者管理、志愿者端「我的资料」、地址、个人中心内容、手写签名板、订阅偏好、年级升级、志愿者证。

## 现行要点

- 后台修改资料变更分队时经 `SquadQueryService` 锁定并校验目标分队容量。普通状态变更按原状态条件更新，不能覆盖刚完成的注销。

- 后台按 id 的操作一律经 `requireRegisteredVolunteer`（游客行读写不了）；改实名资料只有超管（手写校验，不挂注解）。
- 全量 PUT 用 `LambdaUpdateWrapper` 显式 `.set()` 才能清空字段，并显式写 `update_time`。
- 换绑手机号：新号与原号都要验证码（没绑过号的第一次只验新号）。
- 跨域展示字段（时长、积分、小组、分队、职务）经各域只读 service 批量取，不直接查外域表；「积分」是**当前余额**（与积分中心同一个数），导出列头与后台详情都叫「积分余额」。
- 年级按学年幂等升级（`grade_upgrade_year`），分界年级不替他升、挂提示。
- 志愿者证令牌是 24 字节随机数（不是 id），核验免登录、只给脱敏字段。小程序码用领域一的 appid / secret，生成不了回退普通二维码。

## 按批次的记录

**2026-12-14 · 缺陷修复**　B13/B14、A01/A02。后台全量更新资料仍须带齐学校和紧急联系人，资料端检查分队有效性，账号状态写入增加并发复核。分队满员测试与个人资料测试共用容器，测试手机号按不同号段生成，避免执行顺序变化时撞唯一键。

**已完成（后台前端补建）**：志愿者管理（`com.hengde.user`）。`AdminVolunteerController` `/a/user/volunteers`：列表(多条件筛选+分页)/详情/修改/停用·恢复/删除/导出/重置密码。鉴权挂 V2 已 seed 的 `user:*` 点（`user:list` 列表+详情/`user:export`/`user:status`/`user:delete`/`user:pwd-reset`，超管 `*` 通配）；**修改实名敏感资料 `user:edit` 写死仅超管**（不入权限点表、不挂注解，`AdminVolunteerService.requireSuperAdmin` 手写 `is_super_admin` 校验，与 organization 同口径）。`AdminVolunteerService`（按计划直接经 auth `VolunteerMapper`+common `CryptoUtil` 读写志愿者表，**managerFlag/权限不碰**——仍归 organization）：列表/导出**仅已实名**(`register_time` 非空)、注销态(2)照常展示并打标；**by-id 操作统一经 `requireRegisteredVolunteer` 拦游客行**（知道游客 id 也读/改/停/删不了）；keyword 纯数字按 phoneHash 精确否则姓名/学校模糊；性别/政治面貌/年级按 code 筛选与修改、非法 code 抛业务异常；`VolunteerQueryDTO` 加 `managerFlag` 筛选（=1 只出管理团队志愿者，供后台活动负责人选人「从管理团队」页签 `GET /a/user/volunteers?managerFlag=1`）；全量 PUT 用 `LambdaUpdateWrapper` 显式 `.set()` 支持清空（school/squadId/性别/政治面貌/年级/紧急联系人传 null=清空；主手机号/紧急联系电话留空=清空密文+hash、改号重算 phoneHash+查重；**wrapper 更新显式写 `update_time`** 绕过 MetaObjectHandler）；重置密码=**清空** `volunteer.password`（V20 起有密码列；管理员不设/不知明文，志愿者之后用手机号验证码登录再自设新密码，亦可自助「忘记密码」；幂等，后台「更多」菜单按 `user:pwd-reset` 显隐）。跨域展示字段经各域只读 service 批量聚合（**不直接捅外域表**）：服务时长/积分/参与活动数取 activity `ServiceRecordService.batchStatsByVolunteerIds`、所在小组名取 organization `GroupQueryService.listActiveGroupNamesByVolunteerIds`、归属分队名取 organization `SquadQueryService.listNamesByIds`。VO 同时给 label+code（前端筛选/编辑回填）。测试 `AdminVolunteerServiceTest` 11/11（Testcontainers MySQL+Redis）。**志愿者端「我的资料」（`/v/user/profile`，`MyProfileController`+`MyProfileService`+`MyProfileVO`/`MyProfileUpdateDTO`，仅需登录走 `StpUtil` 取本人 id）**：`GET` 回本人完整资料（含 `no` 编号=volunteer.id 字符串[小程序「我的」页顶部编号展示]、解密手机号、身份证回完整号（本人查看自己，另留脱敏尾号）、政治面貌/年级 code+label、+ 跨域聚合时长/积分/活动数/小组名/分队名，与管理端详情同源 service；**游客也可取**不要求已实名，实名字段空 `registered=false`）；`PATCH` 部分更新（仅传非空字段才改，避免误清空）可改 **头像/i志愿者码/昵称[全局唯一去重，V21]/学校/年级/政治面貌/地址/紧急联系方式**；**手机号走 `PUT /v/user/phone`**（`changePhone`：新号 scene=change-phone 短信验证 + 查重不撞它号 + 同步改 phone 密文/phoneHash；`SmsScene.CHANGE_PHONE` 已加入 auth 发码白名单）；**姓名/身份证「不可修改」**（实名字段仅后台超管 `PUT /a/user/volunteers/{id}` 可改，保实名认证完整性）；紧急联系方式非空须为合法手机号且与本人号不同；service 直接收 volunteerId 不碰 Sa-Token 便于单测；`MyProfileUpdateDTO`/`ChangePhoneDTO` 加 `@JsonIgnoreProperties(ignoreUnknown=true)`（自建 ObjectMapper 默认 FAIL_ON_UNKNOWN 开）；`MyProfileVO.iVolunteerCodeUrl` 加 `@JsonProperty` 锁 JSON 名消歧义。**头像/i志愿者码上传**走 `POST /v/files/profile-image`（`VolunteerFileUploadController`，`dir=avatar|ivcode` 限图片、仅需登录无 activity:publish；小程序 `uploadProfileImage`/`uploadVolunteerCode` 选图→真实上传换 URL 再存，不再存 tempFilePath；i志愿者码 URL 经 `PATCH /v/user/profile` 的 `iVolunteerCodeUrl` 落库）。小程序 `mine/profile.js`：年级 code 用 `18-index`（页面 GRADES 倒序）、手机号只读+羽毛笔图标走改绑 sheet、i志愿者码/头像为「标签下方+号上传框」、昵称只读；基本信息页可改/必填项标题前置珊瑚粉 `*`。测试 `MyProfileServiceTest`（实名/游客读取、更新、非法年级、紧急号=本人号、改绑成功/错码/占用）。

**V4 个人中心补全批（V66–V68，2026-09-17）**：① **地址管理** `/v/user/addresses`（`AddressService`，Row 40）：增删改、置顶、取消置顶，收件电话密文；**一人至多一条置顶**（生成列唯一键 `uk_active_top`）、**最多 20 个**。⚠️ 按人的 Redisson 锁 `lock:address:volunteer:` 真正承重的是「最多 20 个」（先数再插）——变异验证去掉锁时并发新增越过上限；**置顶的串行化其实由「清旧置顶」那条 UPDATE 本身提供**（它按 `idx_volunteer` 扫到并锁住这个人的全部地址行，并发置顶在行锁上排队），去掉锁置顶用例照样绿，所以别把那把锁当成置顶正确性的依据。② **个人中心内容** `/v/user/center-contents/{key}` 读、`/a/user/center-contents/{key}` 写（`user:center-content`）：key 只认 `insurance`（Row 42 我的保险）/ `customer-service`（Row 48 联系客服），所有人看同一份的标题 + 正文 + 图片，整份替换；图片只收本系统传到 `center/` 下的（后台上传新增 dir `center`）。③ **手写签名板** `PUT/DELETE /v/user/pad-signature`：`volunteer.pad_signature_url`，**与注册协议签名 `signature_url` 分开**（那是协议留痕），只收 `signature/` 下的本系统上传。④ **订阅通知** `/v/user/notify-preferences`：调 auth 的 `NotifyPreferenceService`（见 auth 行）。⑤ **年级每年 9 月升一级**（Row 25，`GradeUpgradeService` + `GradeUpgradeJob` 每日 `@Scheduled`，`hengde.user.grade-upgrade.*`）：**按学年幂等**——`volunteer.grade_upgrade_year` 记「年级已对应到哪个学年」（`Grade.schoolYearOf`，9 月 1 日为界），UPDATE 只动小于当前学年的行并同时推到当前学年，重跑什么也不改、某年 9 月 1 日停机之后也补得上；**分界年级（`Grade.isStageEnd`：六年级 / 九年级 / 高三 / 大三 / 大四 / 大五）不替他升**，挂 `grade_prompt_pending`，`GET /v/user/profile` 出 `gradePromptPending`，本人 `PATCH` 带 `grade` 即清除并置学年；毕业不再处理，注销 / 游客不动，没记学年的行只补基线不升。注册（auth）与后台改年级也记当前学年。存量按注册时间回填（V68，已知注册后改过年级的人上线当年可能多升一级）。⚠️ 升级是全表 UPDATE，`GradeUpgradeServiceTest` 用独有属性强制起自己的上下文与容器，否则会改掉同库其它用例的人。意见反馈是问卷引擎场景 4（见 organization 行）。测试：`PersonalCenterTest` 4、`GradeUpgradeServiceTest` 2（含 4 线程同时跑每人只升一次）、`AddressConcurrencyTest` 2 + 1 条 `@Tag("stress")`（30 人 900 次乱序增删改置顶，至多一条置顶、不越上限、零异常）、auth 的 `NotifyPreferenceTest` 3、api 的 `PersonalCenterApiFlowTest`（**必跑**：真实上传签名图、后台设客服、关可关的与不可关的提醒、意见反馈交两次不进问卷列表）。user 全量 29。十一处变异均已验证必红：地址不上锁（并发新增越上限）/ 置顶不清旧的 / 改地址不限本人 / 升级不看学年 / 分界年级也自动升 / 本人改年级不清提示 / 短信不看订阅偏好 / 不可关闭的话题听库里的关闭 / 个人中心图片与签名板不核本系统上传（两处）/ 意见反馈混进问卷列表。

**V4 临时负责人考试批**：`MyProfileVO` 加 `duty`（Row 24：「活动临时负责人」/「志愿者」/「游客」）、`tempLeader`、`tempLeaderExpireTime`，资格取 organization 的 `TempLeaderQueryService` 现算、到期或撤销即变回志愿者（`TempLeaderDutyTest`）。

**V4 志愿者证批（V76，2026-09-17）**：Row 26 / D11。`user_volunteer_card` 一人一张（`VolunteerCardService`，首次打开 get-or-create、撞 `uk_volunteer` 读回赢家），只存扫码令牌——**24 字节随机数 base64url 共 32 个字符（小程序码 scene 上限），不是志愿者 id**（核验免登录，裸 id 可枚举＝公开名册）；`token` 列 `ascii_bin`（base64url 区分大小写）；本人 `POST /v/user/volunteer-card/reset` 换令牌、旧码即失效。**公开核验** `GET /v/user/volunteer-cards/verify?token=` 登记在 `SaTokenConfigure` 公开清单，只给 Q5 那几项（头像 / 姓名 `MaskUtil.maskName` / 编号 / 注册时间 / 时长 / 次数，与排行榜同口径），未知 / 旧令牌 / 持证人停用注销一律「志愿者证无效或已失效」；出参字段集合由反射用例钉住。码图：auth 新增 `MiniappCodeService`（`wxacode.getUnlimited`，没配或失败返回 null 不抛），按令牌缓存 Redis；生成不了回退普通二维码（`hengde.user.card.verify-url` + `?token=`，留空为 `hengde-volunteer-card:令牌`）。⚠️ 小程序码未端到端验证。签发时间**取整到秒**（DATETIME 四舍五入，首次出参与之后读库差一秒，用例当场撞出）。测试：`VolunteerCardServiceTest` 4 + 1 条 `@Tag("stress")`（40 人 800 次乱序打开 / 重置 / 核验旧令牌与垃圾令牌，断言一人一张、令牌互不相同、当前令牌核验得通、重置次数相符、零异常）、`VolunteerCardMiniappCodeTest`（替身微信：scene＝令牌、缓存只调一次、失败回退）、api 的 `VolunteerCardApiFlowTest`（**必跑**：不带 token 核验可达、不含手机号、重置后旧码失效）。十一处变异均已验证必红（clean 构建）：令牌用志愿者 id / 核验给完整姓名 / 重置不换令牌 / 核验不看持证人状态 / 并发发证不读回赢家 / 核验端点没登记公开（HTTP 401）/ token 列去掉 ascii_bin（大小写翻转的令牌也核验得通）/ 时长按整小时截断 / 小程序码不走缓存 / 小程序码失败不回退 / 公开出参长出手机号。⚠️ 基线曾因用例断言「令牌不含 id 这串数字」而红——id 只有一两位时随机令牌碰巧包含它，**断言不变量要写成与数据规模无关的形状**。依赖方向 user→common/auth/organization/activity（无环；经 activity 传递引入 redisson starter 故测试需 Redis 容器）；api pom 已加 user 依赖

**地址置顶死锁（2026-10-17 压测撞出）**：`AddressConcurrencyTest` 的 stress 用例三次里两次死锁。InnoDB 死锁报告：置顶时清旧置顶那条
`UPDATE user_address SET is_top = 0 … WHERE volunteer_id = ? AND is_top = 1` 被走成全表主键扫描（186 个行锁），与另一个人的同一条语句、第三个人新增地址的 INSERT 成环。
按「别做范围 UPDATE」的规矩改：这个人的地址写操作本就在 `lock:address:volunteer:` 里串行，先普通读找出旧的置顶 id，再按主键逐条清。改后该用例连跑通过。

**「累计积分」改叫「积分余额」（2026-10-23 端到端）**：`VolunteerServiceStatsView.points` 自 V24 起就是账本余额，
可后台志愿者详情、导出列头、`AdminVolunteerListVO` 注释还写着「累计积分（已发放）」——兑换或发起小组扣过分之后，同一个人在积分中心是「累计获得 60 / 余额 10」，
志愿者详情却显示「累计积分 10」。只改了名字，数没变。
