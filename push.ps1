# 一键推送到 GitHub
#
# 用法：
#   1. 到 https://github.com/settings/tokens 生成 classic PAT，勾选 repo
#   2. 在 PowerShell 里执行：
#        .\push.ps1 -Token 'ghp_xxxxxxxxxxxx'
#   3. 脚本会自动查出你的用户名、建仓库、推送、并把令牌从 git 配置里抹掉
#
# 仓库名默认用 ASCII slug（URL 干净），中文全名写进仓库描述。

param(
    [Parameter(Mandatory = $true)]
    [string]$Token,

    # 仓库 slug（URL 里的名字）
    [string]$Repo = 'fanjia-village-expansion',

    # 仓库描述（中文全名放这里）
    [string]$Description = '凡家物语·村庄扩张（半成品）— MCA Reborn 中文分叉：村民自治与村庄扩张实验',

    # 公开仓库
    [switch]$Private
)

$ErrorActionPreference = 'Stop'
$RepoDir = 'D:\6458\_publish\mca-chs'

# ---------- 1. 校验令牌并取用户名 ----------
Write-Host "[1/5] 校验令牌…" -ForegroundColor Cyan
$headers = @{
    Authorization          = "token $Token"
    'User-Agent'           = 'dsh'
    Accept                 = 'application/vnd.github+json'
    'X-GitHub-Api-Version' = '2022-11-28'
}

try {
    $me = Invoke-RestMethod -Uri 'https://api.github.com/user' -Headers $headers
} catch {
    throw "令牌无效或已过期（$($_.Exception.Message)）。请重新生成 PAT 并确认勾选了 repo 权限。"
}
$User = $me.login
Write-Host "      账号：$User" -ForegroundColor Green

# ---------- 2. 检查仓库是否已存在 ----------
Write-Host "[2/5] 检查仓库 $User/$Repo …" -ForegroundColor Cyan
$exists = $true
try {
    Invoke-RestMethod -Uri "https://api.github.com/repos/$User/$Repo" -Headers $headers | Out-Null
} catch {
    if ($_.Exception.Response.StatusCode.value__ -eq 404) { $exists = $false }
    else { throw }
}

if ($exists) {
    Write-Host "      仓库已存在，跳过创建" -ForegroundColor Yellow
} else {
    Write-Host "      创建仓库…" -ForegroundColor Cyan
    $body = @{
        name        = $Repo
        description = $Description
        private     = [bool]$Private
        has_issues  = $true
        has_wiki    = $false
        auto_init   = $false
    } | ConvertTo-Json
    Invoke-RestMethod -Method Post -Uri 'https://api.github.com/user/repos' `
        -Headers $headers -Body $body -ContentType 'application/json' | Out-Null
    $vis = if ($Private) { '私有' } else { '公开' }
    Write-Host "      已创建（$vis）" -ForegroundColor Green
}

# ---------- 3. 关联远程 ----------
Write-Host "[3/5] 关联远程…" -ForegroundColor Cyan
Set-Location $RepoDir

if (-not (Test-Path (Join-Path $RepoDir '.git'))) {
    throw "找不到本地仓库：$RepoDir"
}

git remote remove origin 2>$null
git remote add origin "https://$User`:$Token@github.com/$User/$Repo.git"
git branch -M main

# ---------- 4. 推送 ----------
Write-Host "[4/5] 推送 main …" -ForegroundColor Cyan
git push -u origin main
if ($LASTEXITCODE -ne 0) { throw "推送失败（git exit $LASTEXITCODE）" }

# 顺带推 tag（如果有）
$tags = git tag
if ($tags) {
    Write-Host "      推送 tag：$($tags -join ', ')" -ForegroundColor Cyan
    git push origin --tags
}

# ---------- 5. 抹掉令牌 ----------
Write-Host "[5/5] 清理令牌…" -ForegroundColor Cyan
git remote set-url origin "https://github.com/$User/$Repo.git"
Write-Host "      远程地址已改回无令牌形式" -ForegroundColor Green

# ---------- 结果 ----------
Write-Host ""
Write-Host "✅ 完成" -ForegroundColor Green
Write-Host "   仓库：https://github.com/$User/$Repo" -ForegroundColor Green
Write-Host "   描述：$Description"
Write-Host ""
Write-Host "下一步建议：" -ForegroundColor Cyan
Write-Host "   • 在仓库页右侧齿轮 → Website 填上游地址：https://github.com/Luke100000/minecraft-comes-alive"
Write-Host "   • Releases → 上传 jar（不要塞进仓库）"
Write-Host "   • 确认 LICENSE 与 README 里的上游署名都在"
