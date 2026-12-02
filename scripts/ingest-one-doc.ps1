# ingest-one-doc.ps1
# 单文档入库小工具：登录 -> 建库(或复用) -> 上传 -> 触发分块 -> 轮询状态 -> 检索自检
#
# 专为学习/调试场景设计：一次只灌一个文件，把每一步的中间结果都打印出来，
# 方便观察 upload 与 chunk 是两个独立阶段、且分块是异步走 RocketMQ 的。
#
# 注意：本文件必须保存为 UTF-8 with BOM，否则 Windows PowerShell 5.1 会按 ANSI 解析导致中文乱码/语法错误。
#
# 用法:
#   .\scripts\ingest-one-doc.ps1 -FilePath "data\help-center\product\产品数据管理\研发物料.md" -KbName "学习-研发物料" -CollectionName "learn_demo"

param(
    [Parameter(Mandatory = $true)][string]$FilePath,
    [string]$KbName = "learn-demo",
    [string]$CollectionName = "learn_demo",
    [string]$BaseUrl = "http://localhost:9090/api/ragent",
    [string]$Username = "admin",
    [string]$Password = "admin",
    [int]$TimeoutSeconds = 180
)

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

function Step($msg) { Write-Host ''; Write-Host "=== $msg ===" -ForegroundColor Cyan }
function Ok($msg) { Write-Host "  [OK] $msg" -ForegroundColor Green }
function Info($msg) { Write-Host "  $msg" -ForegroundColor Gray }
function Bad($msg) { Write-Host "  [FAIL] $msg" -ForegroundColor Red }

# ---------- 0. 前置检查 ----------
Step '0. 前置检查'
if (-not (Test-Path $FilePath)) { throw "文件不存在: $FilePath" }
$item = Get-Item $FilePath
$sizeKB = [math]::Round($item.Length / 1KB, 1)
Ok "待入库文件: $($item.Name)  ($sizeKB KB)"

# ---------- 1. 登录 ----------
Step '1. 登录'
$loginBody = @{ username = $Username; password = $Password } | ConvertTo-Json
$loginResp = Invoke-RestMethod -Uri "$BaseUrl/auth/login" -Method Post -Body $loginBody -ContentType 'application/json'
if ($loginResp.code -ne '0') { throw "登录失败: $($loginResp.message)" }
$token = $loginResp.data.token
$headers = @{ Authorization = $token }
Ok "登录成功，userId=$($loginResp.data.userId) role=$($loginResp.data.role)"

# ---------- 2. 建库或复用 ----------
Step '2. 知识库'
$listQuery = 'page.current=1&page.size=100'
$listResp = Invoke-RestMethod -Uri "$BaseUrl/knowledge-base?$listQuery" -Headers $headers
# 按 collectionName 查找（而非名称）：collection 才是向量空间的真实标识，
# 且中文库名经命令行传参容易被控制台编码破坏，用 collection 判定更稳
$existing = $listResp.data.records | Where-Object { $_.collectionName -eq $CollectionName } | Select-Object -First 1

if ($existing) {
    $kbId = $existing.id
    Info "已存在该 collection 的知识库，复用 kbId=$kbId name=$($existing.name) 已有文档 $($existing.documentCount) 个"
}
else {
    $createBody = @{
        name           = $KbName
        embeddingModel = 'text-embedding-v3'
        collectionName = $CollectionName
    } | ConvertTo-Json
    $createResp = Invoke-RestMethod -Uri "$BaseUrl/knowledge-base" -Method Post -Headers $headers -Body $createBody -ContentType 'application/json'
    if ($createResp.code -ne '0') { throw "建库失败: $($createResp.message)" }
    $kbId = $createResp.data
    Ok "知识库创建成功 kbId=$kbId collection=$CollectionName"
}

# ---------- 3. 上传（PowerShell 5.1 无 -Form，改用 curl.exe 传 multipart） ----------
Step '3. 上传文件（只落对象存储 + 建记录，还没分块）'
$uploadUrl = "$BaseUrl/knowledge-base/$kbId/docs/upload"
$curlArgs = @(
    '-s', '-S', '-X', 'POST', $uploadUrl,
    '-H', "Authorization: $token",
    '-F', "file=@$($item.FullName)",
    '-F', 'sourceType=file',
    '-F', 'processMode=chunk'
)
$raw = & curl.exe @curlArgs 2>&1
$uploadResp = $raw | ConvertFrom-Json
if ($uploadResp.code -ne '0') { throw "上传失败: $($uploadResp.message)  raw=$raw" }
$docId = $uploadResp.data.id
Ok "上传成功 docId=$docId status=$($uploadResp.data.status)"
Info '此时数据库有文档记录，但 chunk 表为空、向量库也没有数据'

# ---------- 4. 触发分块 ----------
Step '4. 触发分块（投递 RocketMQ 消息，异步执行）'
$chunkStart = Get-Date
$chunkResp = Invoke-RestMethod -Uri "$BaseUrl/knowledge-base/docs/$docId/chunk" -Method Post -Headers $headers
if ($chunkResp.code -ne '0') { throw "触发分块失败: $($chunkResp.message)" }
Ok '已投递分块消息，开始轮询状态'

# ---------- 5. 轮询状态 ----------
Step '5. 轮询文档状态'
$status = $null
$lastStatus = $null
while (((Get-Date) - $chunkStart).TotalSeconds -lt $TimeoutSeconds) {
    Start-Sleep -Milliseconds 1500
    $docResp = Invoke-RestMethod -Uri "$BaseUrl/knowledge-base/docs/$docId" -Headers $headers
    $status = $docResp.data.status
    if ($status -ne $lastStatus) {
        $elapsed = [math]::Round(((Get-Date) - $chunkStart).TotalSeconds, 1)
        Info "$elapsed s -> $status"
        $lastStatus = $status
    }
    if ($status -eq 'success' -or $status -eq 'failed') { break }
}

$totalSec = [math]::Round(((Get-Date) - $chunkStart).TotalSeconds, 1)
if ($status -eq 'success') {
    $docResp = Invoke-RestMethod -Uri "$BaseUrl/knowledge-base/docs/$docId" -Headers $headers
    Ok "分块完成，用时 $totalSec s，chunk 数 = $($docResp.data.chunkCount)"
}
elseif ($status -eq 'failed') {
    Bad "分块失败，用时 $totalSec s。去后端日志搜 docId=$docId 找原因"
    exit 1
}
else {
    Bad "超时（$TimeoutSeconds s），当前状态 $status。稍后用 GET /knowledge-base/docs/$docId 查看"
    exit 1
}

# ---------- 6. 检索自检 ----------
Step '6. 检索自检（走 /rag/eval，只检索不生成回答）'
$probe = '研发物料类型是什么'
Info "提问: $probe"
$encoded = [uri]::EscapeDataString($probe)
$evalResp = Invoke-RestMethod -Uri "$BaseUrl/rag/eval?question=$encoded" -Headers $headers
if ($evalResp.code -eq '0') {
    Info "耗时: $($evalResp.data.latencyMs) ms"
    Info "召回 chunk 数: $($evalResp.data.retrievedChunkIds.Count)"
    Info "命中文档: $($evalResp.data.retrievedDocIds -join ', ')"
    $first = $evalResp.data.retrievedContexts | Select-Object -First 1
    if ($first) {
        Info '首个上下文前 120 字:'
        $preview = $first.Substring(0, [Math]::Min(120, $first.Length)).Replace("`n", ' ').Replace("`r", '')
        Write-Host "    $preview" -ForegroundColor DarkGray
    }
}
else {
    Info "评测接口返回: $($evalResp.message)（确认 ragent.eval.enabled=true）"
}

# ---------- 汇总 ----------
Write-Host ''
Write-Host '========== 汇总 ==========' -ForegroundColor Cyan
Write-Host "  kbId        : $kbId"
Write-Host "  docId       : $docId"
Write-Host "  collection  : $CollectionName"
Write-Host "  分块耗时    : $totalSec s"
Write-Host "  chunk 数    : $($docResp.data.chunkCount)"
Write-Host ''
Write-Host '  下一步可查:' -ForegroundColor Gray
Write-Host "    GET $BaseUrl/knowledge-base/docs/$docId" -ForegroundColor Gray
Write-Host "    GET $BaseUrl/rag/eval?question=你的问题" -ForegroundColor Gray
Write-Host '  清理:' -ForegroundColor Gray
Write-Host "    DELETE $BaseUrl/knowledge-base/docs/$docId" -ForegroundColor Gray
Write-Host "    DELETE $BaseUrl/knowledge-base/$kbId" -ForegroundColor Gray
