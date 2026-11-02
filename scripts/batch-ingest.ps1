<#
.SYNOPSIS
    批量上传 help-center 文档到知识库并触发分块

.DESCRIPTION
    1. 登录获取 Token
    2. 创建知识库（如已存在可跳过）
    3. 遍历 help-center 目录，逐个上传 .md 文件
    4. 全部上传完成后，逐个触发分块

.USAGE
    .\batch-ingest.ps1
    或自定义参数：
    .\batch-ingest.ps1 -BaseUrl "http://localhost:9090" -Username "admin" -Password "admin" -KbName "help-center" -EmbeddingModel "qwen-emb-8b"
#>

param(
    [string]$BaseUrl = "http://localhost:9090",
    [string]$Username = "admin",
    [string]$Password = "admin",
    [string]$KbName = "help-center",
    [string]$EmbeddingModel = "qwen-emb-8b",
    [string]$CollectionName = "rag_default_store",
    [string]$DocRoot = "F:\Project Repository\ragent\data\help-center\product",
    [int]$UploadDelayMs = 300,
    [int]$ChunkDelayMs = 200
)

$ErrorActionPreference = "Stop"
$ApiPrefix = "$BaseUrl/api/ragent"

function Write-Step($msg) {
    Write-Host "`n===== $msg =====" -ForegroundColor Cyan
}

function Write-Ok($msg) {
    Write-Host "  [OK] $msg" -ForegroundColor Green
}

function Write-Warn($msg) {
    Write-Host "  [WARN] $msg" -ForegroundColor Yellow
}

function Write-Fail($msg) {
    Write-Host "  [FAIL] $msg" -ForegroundColor Red
}

# ============================================================
# 1. 登录获取 Token
# ============================================================
Write-Step "登录获取 Token"

$loginBody = @{ username = $Username; password = $Password } | ConvertTo-Json
try {
    $loginResp = Invoke-RestMethod `
        -Uri "$ApiPrefix/auth/login" `
        -Method Post `
        -ContentType "application/json" `
        -Body $loginBody
    $token = $loginResp.data.tokenValue
    if (-not $token) {
        $token = $loginResp.data.token
    }
    if (-not $token) {
        Write-Fail "登录返回中未找到 token，完整响应："
        $loginResp | ConvertTo-Json -Depth 5 | Write-Host
        exit 1
    }
    Write-Ok "Token: $($token.Substring(0, [Math]::Min(16, $token.Length)))..."
} catch {
    Write-Fail "登录失败: $_"
    exit 1
}

$headers = @{ Authorization = $token }

# ============================================================
# 2. 创建知识库（如已存在则复用）
# ============================================================
Write-Step "创建/查找知识库: $KbName"

$kbId = $null

try {
    $kbListResp = Invoke-RestMethod `
        -Uri "$ApiPrefix/knowledge-base?page.current=1&page.size=100" `
        -Method Get `
        -Headers $headers

    $existingKb = $kbListResp.data.records | Where-Object { $_.name -eq $KbName } | Select-Object -First 1
    if ($existingKb) {
        $kbId = $existingKb.id
        Write-Ok "知识库已存在，复用: kbId=$kbId"
    }
} catch {
    Write-Warn "查询知识库列表失败，尝试直接创建: $_"
}

if (-not $kbId) {
    $createKbBody = @{
        name           = $KbName
        embeddingModel = $EmbeddingModel
        collectionName = $CollectionName
    } | ConvertTo-Json

    try {
        $createResp = Invoke-RestMethod `
            -Uri "$ApiPrefix/knowledge-base" `
            -Method Post `
            -ContentType "application/json" `
            -Headers $headers `
            -Body $createKbBody
        $kbId = $createResp.data
        Write-Ok "知识库创建成功: kbId=$kbId"
    } catch {
        Write-Fail "创建知识库失败: $_"
        exit 1
    }
}

# ============================================================
# 3. 扫描文档目录
# ============================================================
Write-Step "扫描文档目录: $DocRoot"

$files = Get-ChildItem -Path $DocRoot -Recurse -Filter "*.md" | Sort-Object FullName
Write-Host "  共发现 $($files.Count) 个 .md 文件"

if ($files.Count -eq 0) {
    Write-Warn "未发现任何 .md 文件，退出"
    exit 0
}

# ============================================================
# 4. 批量上传文档
# ============================================================
Write-Step "批量上传文档"

$uploadedDocs = @()
$failedUploads = @()
$uploadCount = 0

foreach ($file in $files) {
    $uploadCount++
    $relativePath = $file.FullName.Substring($DocRoot.Length).TrimStart("\")
    Write-Host ("  [{0}/{1}] 上传: {2}" -f $uploadCount, $files.Count, $relativePath) -NoNewline

    try {
        $response = Invoke-RestMethod `
            -Uri "$ApiPrefix/knowledge-base/$kbId/docs/upload" `
            -Method Post `
            -Headers $headers `
            -Form @{
                file           = Get-Item -Path $file.FullName
                sourceType     = "file"
                processMode    = "chunk"
                chunkStrategy  = "structure_aware"
                chunkConfig    = '{"targetChars":1400,"maxChars":1800,"minChars":600,"overlapChars":0}'
            }

        $docId = $response.data.id
        $docName = $response.data.docName
        $uploadedDocs += @{ docId = $docId; docName = $docName; file = $relativePath }
        Write-Host " -> docId=$docId" -ForegroundColor Green
    } catch {
        Write-Host " -> FAILED" -ForegroundColor Red
        Write-Fail "  $relativePath : $_"
        $failedUploads += $relativePath
    }

    if ($UploadDelayMs -gt 0) {
        Start-Sleep -Milliseconds $UploadDelayMs
    }
}

Write-Host "`n  上传完成: 成功=$($uploadedDocs.Count), 失败=$($failedUploads.Count)"

if ($uploadedDocs.Count -eq 0) {
    Write-Fail "没有成功上传的文档，退出"
    exit 1
}

# ============================================================
# 5. 批量触发分块
# ============================================================
Write-Step "批量触发分块"

$chunkCount = 0
$failedChunks = @()

foreach ($doc in $uploadedDocs) {
    $chunkCount++
    Write-Host ("  [{0}/{1}] 分块: {2} (docId={3})" -f $chunkCount, $uploadedDocs.Count, $doc.file, $doc.docId) -NoNewline

    try {
        Invoke-RestMethod `
            -Uri "$ApiPrefix/knowledge-base/docs/$($doc.docId)/chunk" `
            -Method Post `
            -Headers $headers | Out-Null
        Write-Host " -> 已触发" -ForegroundColor Green
    } catch {
        Write-Host " -> FAILED" -ForegroundColor Red
        Write-Fail "  $($doc.file): $_"
        $failedChunks += $doc.file
    }

    if ($ChunkDelayMs -gt 0) {
        Start-Sleep -Milliseconds $ChunkDelayMs
    }
}

# ============================================================
# 6. 汇总
# ============================================================
Write-Step "执行汇总"

Write-Host @"
  知识库:       $KbName (kbId=$kbId)
  文档总数:     $($files.Count)
  上传成功:     $($uploadedDocs.Count)
  上传失败:     $($failedUploads.Count)
  分块触发:     $($uploadedDocs.Count - $failedChunks.Count)
  分块失败:     $($failedChunks.Count)
"@

if ($failedUploads.Count -gt 0) {
    Write-Host "`n  上传失败的文件:" -ForegroundColor Yellow
    $failedUploads | ForEach-Object { Write-Host "    - $_" -ForegroundColor Yellow }
}

if ($failedChunks.Count -gt 0) {
    Write-Host "`n  分块失败的文件:" -ForegroundColor Yellow
    $failedChunks | ForEach-Object { Write-Host "    - $_" -ForegroundColor Yellow }
}

Write-Host "`n  分块是异步执行的（MQ），请稍后在前端或通过以下命令查看进度："
Write-Host "  GET $ApiPrefix/knowledge-base/$kbId/docs?page.current=1&page.size=50" -ForegroundColor Gray
Write-Host ""