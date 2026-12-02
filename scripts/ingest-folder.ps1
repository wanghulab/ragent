# ingest-folder.ps1
# 批量入库：一个目录下的所有文档灌进同一个知识库，逐篇 upload → chunk → 轮询状态，最后出汇总表
#
# 与 ingest-one-doc.ps1 的区别：登录/建库只做一次；每篇记录 chunk 数与分块耗时，失败不中断，
# 最后统一列出失败清单——阶段 6 全量入库（9143 篇）就是把这个脚本换成「按目录批次 + checkpoint」。
#
# 注意：本文件必须保存为 UTF-8 with BOM，否则 Windows PowerShell 5.1 会按 ANSI 解析导致中文乱码/语法错误。
#
# 用法:
#   .\scripts\ingest-folder.ps1 -Folder "data\help-center\product\产品数据管理" -CollectionName "learn_demo"
#   .\scripts\ingest-folder.ps1 -Folder "..." -CollectionName "pd_demo" -SkipIfExists -Limit 5

param(
    [Parameter(Mandatory = $true)][string]$Folder,
    [string]$KbName = "learn-demo",
    [string]$CollectionName = "learn_demo",
    [string]$BaseUrl = "http://localhost:9090/api/ragent",
    [string]$Username = "admin",
    [string]$Password = "admin",
    [string]$Include = "*.md",
    [int]$PerDocTimeoutSeconds = 300,
    [int]$Limit = 0,
    [switch]$SkipIfExists
)

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

function Step($msg) { Write-Host ''; Write-Host "=== $msg ===" -ForegroundColor Cyan }
function Ok($msg) { Write-Host "  [OK] $msg" -ForegroundColor Green }
function Info($msg) { Write-Host "  $msg" -ForegroundColor Gray }
function Bad($msg) { Write-Host "  [FAIL] $msg" -ForegroundColor Red }

# ---------- 0. 前置检查 ----------
Step '0. 前置检查'
if (-not (Test-Path $Folder)) { throw "目录不存在: $Folder" }
$files = Get-ChildItem -Path $Folder -Filter $Include -File | Sort-Object Name
if ($Limit -gt 0) { $files = $files | Select-Object -First $Limit }
if (-not $files) { throw "目录下没有匹配 $Include 的文件: $Folder" }
$totalKB = [math]::Round((($files | Measure-Object Length -Sum).Sum) / 1KB, 1)
Ok "待入库 $($files.Count) 篇，合计 $totalKB KB"

# ---------- 1. 登录 ----------
Step '1. 登录'
$loginBody = @{ username = $Username; password = $Password } | ConvertTo-Json
$loginResp = Invoke-RestMethod -Uri "$BaseUrl/auth/login" -Method Post -Body $loginBody -ContentType 'application/json'
if ($loginResp.code -ne '0') { throw "登录失败: $($loginResp.message)" }
$token = $loginResp.data.token
$headers = @{ Authorization = $token }
Ok "登录成功 userId=$($loginResp.data.userId)"

# ---------- 2. 建库或复用 ----------
Step '2. 知识库'
$listResp = Invoke-RestMethod -Uri "$BaseUrl/knowledge-base?page.current=1&page.size=100" -Headers $headers
$existing = $listResp.data.records | Where-Object { $_.collectionName -eq $CollectionName } | Select-Object -First 1
if ($existing) {
    $kbId = $existing.id
    Info "复用 kbId=$kbId name=$($existing.name) 现有文档 $($existing.documentCount) 个"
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

# ---------- 3. 已存在文档集（可选跳过） ----------
$existingNames = @{}
if ($SkipIfExists) {
    $docResp = Invoke-RestMethod -Uri "$BaseUrl/knowledge-base/$kbId/docs?page.current=1&page.size=500" -Headers $headers
    foreach ($d in $docResp.data.records) { $existingNames[$d.docName] = $d.status }
    Info "库内已有 $($existingNames.Count) 篇文档记录，同名将跳过"
}

# ---------- 4. 逐篇入库 ----------
Step "3. 逐篇入库（共 $($files.Count) 篇）"
$results = New-Object System.Collections.ArrayList
$i = 0
foreach ($file in $files) {
    $i++
    $prefix = "[$i/$($files.Count)] $($file.Name)"
    if ($SkipIfExists -and $existingNames.ContainsKey($file.Name)) {
        Info "$prefix 跳过（已存在，status=$($existingNames[$file.Name])）"
        [void]$results.Add([pscustomobject]@{
                FileName = $file.Name; Status = 'skipped'; ChunkCount = $null; Seconds = $null; DocId = $null; Message = "$($existingNames[$file.Name])"
            })
        continue
    }

    $started = Get-Date
    $docId = $null
    try {
        $curlArgs = @(
            '-s', '-S', '-X', 'POST', "$BaseUrl/knowledge-base/$kbId/docs/upload",
            '-H', "Authorization: $token",
            '-F', "file=@$($file.FullName)",
            '-F', 'sourceType=file',
            '-F', 'processMode=chunk'
        )
        $raw = & curl.exe @curlArgs 2>&1
        $uploadResp = $raw | ConvertFrom-Json
        if ($uploadResp.code -ne '0') { throw "上传失败: $($uploadResp.message)" }
        $docId = $uploadResp.data.id

        $chunkResp = Invoke-RestMethod -Uri "$BaseUrl/knowledge-base/docs/$docId/chunk" -Method Post -Headers $headers
        if ($chunkResp.code -ne '0') { throw "触发分块失败: $($chunkResp.message)" }

        $status = $null
        while (((Get-Date) - $started).TotalSeconds -lt $PerDocTimeoutSeconds) {
            Start-Sleep -Milliseconds 1200
            $doc = (Invoke-RestMethod -Uri "$BaseUrl/knowledge-base/docs/$docId" -Headers $headers).data
            $status = $doc.status
            if ($status -eq 'success' -or $status -eq 'failed') { break }
        }

        $sec = [math]::Round(((Get-Date) - $started).TotalSeconds, 1)
        if ($status -eq 'success') {
            Ok "$prefix → success，chunk=$($doc.chunkCount)，$sec s"
            [void]$results.Add([pscustomobject]@{
                    FileName = $file.Name; Status = 'success'; ChunkCount = $doc.chunkCount; Seconds = $sec; DocId = $docId; Message = ''
                })
        }
        else {
            Bad "$prefix → $status（$sec s）"
            [void]$results.Add([pscustomobject]@{
                    FileName = $file.Name; Status = $status; ChunkCount = $doc.chunkCount; Seconds = $sec; DocId = $docId; Message = '状态未到 success'
                })
        }
    }
    catch {
        $sec = [math]::Round(((Get-Date) - $started).TotalSeconds, 1)
        Bad "$prefix → 异常：$($_.Exception.Message)"
        [void]$results.Add([pscustomobject]@{
                FileName = $file.Name; Status = 'error'; ChunkCount = $null; Seconds = $sec; DocId = $docId; Message = $_.Exception.Message
            })
    }
}

# ---------- 5. 汇总 ----------
Step '4. 汇总'
$success = @($results | Where-Object { $_.Status -eq 'success' })
$failed = @($results | Where-Object { $_.Status -ne 'success' -and $_.Status -ne 'skipped' })
$skipped = @($results | Where-Object { $_.Status -eq 'skipped' })
$totalChunks = ($success | Measure-Object -Property ChunkCount -Sum).Sum
$avgSec = if ($success.Count -gt 0) { [math]::Round((($success | Measure-Object -Property Seconds -Average).Average), 1) } else { 0 }

Write-Host "  成功 $($success.Count) / 跳过 $($skipped.Count) / 失败 $($failed.Count)" -ForegroundColor Cyan
Write-Host "  产出 chunk 总数 : $totalChunks" -ForegroundColor Cyan
Write-Host "  平均分块耗时    : $avgSec s/篇" -ForegroundColor Cyan

if ($failed.Count -gt 0) {
    Write-Host ''
    Write-Host '  失败清单：' -ForegroundColor Red
    $failed | ForEach-Object { Write-Host "    $($_.FileName) : $($_.Status) $($_.Message)" -ForegroundColor Red }
}

$reportDir = Join-Path "scripts" "logs"
New-Item -ItemType Directory -Force -Path $reportDir | Out-Null
$report = Join-Path $reportDir ("ingest-folder-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".csv")
$results | Export-Csv -Path $report -NoTypeInformation -Encoding UTF8
Write-Host ''
Write-Host "  明细已写入 $report" -ForegroundColor Gray
