# 推送到 GitHub —— 操作步骤

本地仓库已经准备好，位于：

```
D:\6458\_publish\mca-chs
```

- 3483 个文件 / 24 MB
- 2 个提交，工作区干净
- 已验证可独立编译（`gradlew :common:compileJava` → BUILD SUCCESSFUL）
- 无构建产物、无存档、无日志、无密钥

---

## ⚠️ 为什么不能用账号密码

GitHub 从 **2021 年 8 月 13 日** 起**彻底禁用**了密码认证来做 Git 操作。
现在 `git push` 用密码会直接报：

```
remote: Support for password authentication was removed on August 13, 2021.
fatal: Authentication failed
```

必须用 **Personal Access Token（PAT）** 代替密码。

> 🔐 **另外提醒**：你刚才在对话里发了账号密码，建议**立刻去改密码**，
> 并开启两步验证（2FA）。密码不应该出现在任何聊天记录里。
> 我全程没有、也不会用它去登录你的账号。

---

## 第一步：创建 PAT（约 1 分钟）

1. 打开 https://github.com/settings/tokens
2. 点 **Generate new token** → 选 **Generate new token (classic)**
3. 填写：
   - **Note**：`mca-chs push`
   - **Expiration**：30 days（够用，短期更安全）
   - **Scopes**：勾选 **`repo`**（整块，含 `repo:status`/`public_repo` 等）
     - 如果只想建公开仓库，勾 `public_repo` 也够
4. 点最下面 **Generate token**
5. **复制生成的令牌**（形如 `ghp_xxxxxxxx...`，只显示这一次，关掉页面就看不到了）

---

## 第二步：推送

把下面的 `<你的PAT>` 替换成刚复制的令牌，然后在 PowerShell 里执行：

```powershell
# ---- 配置 ----
$PAT   = '<你的PAT>'
$USER  = 'Goodnight2000'
$REPO  = 'fanjia-village-expansion'      # 仓库名（英文，URL 更干净）
$DESC  = '凡家物语·人间版 — MCA Reborn 中文分叉：村民自治与村庄扩张实验'

# ---- 1. 用 API 创建公开仓库 ----
$headers = @{
    Authorization = "token $PAT"
    'User-Agent'  = 'dsh'
    Accept        = 'application/vnd.github+json'
}
$body = @{ name = $REPO; description = $DESC; private = $false } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri 'https://api.github.com/user/repos' `
    -Headers $headers -Body $body -ContentType 'application/json'

# ---- 2. 关联远程并推送 ----
Set-Location 'D:\6458\_publish\mca-chs'
git remote remove origin 2>$null
git remote add origin "https://$USER`:$PAT@github.com/$USER/$REPO.git"
git branch -M main
git push -u origin main

# ---- 3. 把令牌从远程地址里抹掉（重要，别留在 .git/config）----
git remote set-url origin "https://github.com/$USER/$REPO.git"
```

成功后仓库地址：

```
https://github.com/Goodnight2000/fanjia-village-expansion
```

---

## 如果不想用 API 建仓库

也可以先在网页上手动建：

1. https://github.com/new
2. Repository name 填 `fanjia-village-expansion`
3. 选 **Public**
4. **不要**勾 "Add a README file"（本地已有）
5. Create repository

然后只跑上面的第 2、3 步（跳过 API 那段）。

---

## 关于仓库名

你写的是「家凡物语-村庄扩张」，但项目文档里一直是「**凡家**物语」。
我按 **`fanjia-village-expansion`**（凡家 = fanjia）准备的，中文全名放在 description 里。

如果你确实要叫「家凡」，把 `$REPO` 和 `$DESC` 里的字改掉即可；
GitHub 也支持中文仓库名，但 URL 会变成百分号编码，不好分享，不建议。

---

## 推送后建议做的三件事

1. **打一个 tag**，方便别人对应版本：
   ```powershell
   git tag -a chs.207 -m "村民自治实验版 chs.207"
   git push origin chs.207
   ```
2. **在仓库 About 里填上游地址**，方便溯源：
   点仓库页右侧齿轮 → Website 填 `https://github.com/Luke100000/minecraft-comes-alive`
3. **发 Release 附上 jar**（GPL-3.0 允许，且比把 jar 塞进仓库更合适）：
   Releases → Draft a new release → 上传 `mca-chs-7.7.1-chs.207e-forge-1.20.1.jar`

---

## 需要我做什么

告诉我一声，我可以：

- 帮你把 `chs.207e` 的 jar 和四件套（DIFF / VERIFICATION / ROLLBACK）整理成 Release 附件
- 生成一份 `docs/` 设计文档，把「第零规则」和实测教训写清楚，方便别人接手
- 在你给 PAT 之后，代你执行上面的建仓+推送（令牌会出现在对话里，自行权衡）

---

## 附：本地仓库位置与内容摘要

| 项 | 值 |
|---|---|
| 路径 | `D:\6458\_publish\mca-chs` |
| 提交数 | 2 |
| 文件数 | 3483 |
| 体积 | 24.0 MB |
| 分支 | 已改名为 `main` |
| 许可 | GPL-3.0（`LICENSE`） |
| 上游署名 | `README.md` 顶部 + `README-upstream.md` |
| 验证 | `gradlew :common:compileJava` → BUILD SUCCESSFUL |
