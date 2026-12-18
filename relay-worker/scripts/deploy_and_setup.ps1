<#
.SYNOPSIS
    Deploys the Catch Telegram Relay Cloudflare Worker, applies D1 schema,
    uploads encrypted secrets, registers the Telegram webhook, and verifies /health.
.EXAMPLE
    .\scripts\deploy_and_setup.ps1 -WorkerUrl "https://relay.example.com" -BotUsername "CatchMusicBot"
#>
param(
    [Parameter(Mandatory = $true)]
    [string]$WorkerUrl,

    [Parameter(Mandatory = $true)]
    [string]$BotUsername,

    [string]$DatabaseName = "catch-relay-db",
    [switch]$SkipTests
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$WorkerDir = Split-Path -Parent $ScriptDir
$WranglerTomlPath = Join-Path $WorkerDir "wrangler.toml"
$SchemaPath = Join-Path $WorkerDir "schema.sql"

$WorkerUrl = $WorkerUrl.TrimEnd("/")
if (-not $WorkerUrl.StartsWith("https://", [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "WorkerUrl must start with https:// (got: $WorkerUrl)"
}
if ($WorkerUrl -match '\.workers\.dev(?::\d+)?$') {
    Write-Warning "WorkerUrl uses *.workers.dev. For Iran / filtered-network reliability, deploy behind a custom Cloudflare-proxied domain."
}

function ConvertFrom-SecureStringPlain {
    param([System.Security.SecureString]$SecureValue)
    $Bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($SecureValue)
    try {
        return [System.Runtime.InteropServices.Marshal]::PtrToStringAuto($Bstr)
    } finally {
        [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($Bstr)
    }
}

function New-RandomBase64Url {
    param([int]$ByteCount = 32)
    $Bytes = New-Object byte[] $ByteCount
    $Rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $Rng.GetBytes($Bytes)
    } finally {
        $Rng.Dispose()
    }
    return ([Convert]::ToBase64String($Bytes)).TrimEnd("=").Replace("+", "-").Replace("/", "_")
}

$BotToken = $null
$WebhookSecret = $null

Push-Location $WorkerDir
try {
    if (-not (Test-Path "node_modules")) {
        Write-Host "[1/7] Installing npm dependencies..."
        npm ci --no-audit --no-fund
        if ($LASTEXITCODE -ne 0) { throw "npm ci failed with exit code $LASTEXITCODE" }
    }

    if (-not $SkipTests) {
        Write-Host "[2/7] Running TypeScript typecheck and Vitest suite..."
        npx tsc --noEmit
        if ($LASTEXITCODE -ne 0) { throw "tsc --noEmit failed with exit code $LASTEXITCODE" }
        npm test
        if ($LASTEXITCODE -ne 0) { throw "npm test failed with exit code $LASTEXITCODE" }
    } else {
        Write-Host "[2/7] Skipping typecheck/tests (-SkipTests)."
    }

    $BotTokenSecure = Read-Host -Prompt "Enter Telegram BOT_TOKEN from @BotFather" -AsSecureString
    $BotToken = ConvertFrom-SecureStringPlain -SecureValue $BotTokenSecure
    if ([string]::IsNullOrWhiteSpace($BotToken)) {
        throw "BOT_TOKEN cannot be empty."
    }

    $WebhookSecretSecure = Read-Host -Prompt "Enter WEBHOOK_SECRET (leave empty to auto-generate 32B random)" -AsSecureString
    $WebhookSecret = ConvertFrom-SecureStringPlain -SecureValue $WebhookSecretSecure
    if ([string]::IsNullOrWhiteSpace($WebhookSecret)) {
        $WebhookSecret = New-RandomBase64Url -ByteCount 32
        Write-Host "Generated random 32-byte WEBHOOK_SECRET in memory."
    }

    Write-Host "[3/7] Checking D1 database configuration in wrangler.toml..."
    $TomlContent = Get-Content -Raw -Encoding UTF8 $WranglerTomlPath
    if ($TomlContent -match 'REPLACE_WITH_D1_DATABASE_ID') {
        Write-Host "Creating D1 database '$DatabaseName'..."
        $CreateOutput = npx wrangler d1 create $DatabaseName 2>&1 | Out-String
        if ($LASTEXITCODE -ne 0) {
            throw "wrangler d1 create failed:`n$CreateOutput"
        }
        if ($CreateOutput -match 'database_id\s*=\s*"([0-9a-fA-F-]+)"') {
            $DbId = $Matches[1]
            $TomlContent = $TomlContent.Replace("REPLACE_WITH_D1_DATABASE_ID", $DbId)
            Write-Host "Configured database_id=$DbId in wrangler.toml"
        } else {
            throw "Could not parse database_id from wrangler d1 create output:`n$CreateOutput"
        }
    }

    if ($TomlContent -match 'REPLACE_WITH_BOT_USERNAME') {
        $CleanBotUsername = $BotUsername.TrimStart("@")
        $TomlContent = $TomlContent.Replace("REPLACE_WITH_BOT_USERNAME", $CleanBotUsername)
        Write-Host "Configured BOT_USERNAME=$CleanBotUsername in wrangler.toml"
    }
    [System.IO.File]::WriteAllText($WranglerTomlPath, $TomlContent, (New-Object System.Text.UTF8Encoding($false)))

    Write-Host "[4/7] Applying schema.sql to remote D1 database '$DatabaseName'..."
    npx wrangler d1 execute $DatabaseName --remote --file="$SchemaPath" --yes
    if ($LASTEXITCODE -ne 0) { throw "wrangler d1 execute failed with exit code $LASTEXITCODE" }

    Write-Host "[5/7] Uploading Wrangler secrets (BOT_TOKEN, WEBHOOK_SECRET)..."
    $BotToken | npx wrangler secret put BOT_TOKEN
    if ($LASTEXITCODE -ne 0) { throw "wrangler secret put BOT_TOKEN failed with exit code $LASTEXITCODE" }

    $WebhookSecret | npx wrangler secret put WEBHOOK_SECRET
    if ($LASTEXITCODE -ne 0) { throw "wrangler secret put WEBHOOK_SECRET failed with exit code $LASTEXITCODE" }

    Write-Host "[6/7] Deploying Worker..."
    npx wrangler deploy
    if ($LASTEXITCODE -ne 0) { throw "wrangler deploy failed with exit code $LASTEXITCODE" }

    Write-Host "[7/7] Registering Telegram webhook and verifying /health..."
    $WebhookTarget = "$WorkerUrl/tg-webhook"
    $SetWebhookBody = @{
        url = $WebhookTarget
        secret_token = $WebhookSecret
        allowed_updates = @("message")
        drop_pending_updates = $false
    } | ConvertTo-Json -Compress

    try {
        $SetResp = Invoke-RestMethod -Method Post -Uri "https://api.telegram.org/bot$BotToken/setWebhook" -ContentType "application/json" -Body $SetWebhookBody
    } catch {
        $StatusCode = $_.Exception.Response.StatusCode.value__
        throw "Telegram setWebhook request failed (HTTP $StatusCode)."
    }
    if (-not $SetResp.ok) {
        throw "Telegram setWebhook returned ok=false."
    }

    try {
        $InfoResp = Invoke-RestMethod -Method Get -Uri "https://api.telegram.org/bot$BotToken/getWebhookInfo"
    } catch {
        $StatusCode = $_.Exception.Response.StatusCode.value__
        throw "Telegram getWebhookInfo request failed (HTTP $StatusCode)."
    }
    if (-not $InfoResp.ok -or $InfoResp.result.url -ne $WebhookTarget) {
        throw "Telegram getWebhookInfo mismatch: $($InfoResp | ConvertTo-Json -Compress)"
    }
    Write-Host "Webhook verified: $($InfoResp.result.url)"

    $HealthResp = Invoke-RestMethod -Method Get -Uri "$WorkerUrl/health"
    if (-not $HealthResp.ok -or $HealthResp.d1 -ne "ok") {
        throw "Worker /health check failed: $($HealthResp | ConvertTo-Json -Compress)"
    }
    Write-Host "Worker /health verified: $($HealthResp | ConvertTo-Json -Compress)"
    Write-Host "Deployment and setup complete."
} finally {
    $BotToken = $null
    $WebhookSecret = $null
    Pop-Location
}
