$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$git  = Join-Path $root 'work\tools\mingit\cmd\git.exe'
$repo = 'LeiGuangTianYi/EvenG2-MD3Music-Lyrics'

# 1. Pull stored credential from git credential manager
$credInput = "protocol=https`nhost=github.com`n`n"
$cred = $credInput | & $git -C $root credential fill
$token = ($cred | Where-Object { $_ -match '^password=' }) -replace '^password=', ''
if (-not $token) { throw 'no token from credential helper' }

$headers = @{
    Authorization = "Bearer $token"
    Accept        = 'application/vnd.github+json'
    'X-GitHub-Api-Version' = '2022-11-28'
}

# 2. Create release
$body = @'
## v0.3.4

### 新增
- 兼容随身听兼容版 MD3Music 6.4.1（`com.apple.android.music`），与标准版 6.3.0（`com.md3music.md3music`）同一模块双版本支持。

### 修复
- 修复歌名 / 歌手字段映射：旧版会把 32 位 id 哈希误填进标题、歌手错位；现在以 Dart 下发的 Map 快照为准，反射兜底不再覆盖正确元数据。
- 运行时按结构特征泛化定位通道分发器与 Song builder，适配 R8 重映射后的类 / 方法签名，不再依赖固定混淆类名。

### 验证
- 真机（小米 17 Ultra / Android 17 / SukiSU + LSPosed）标准版 6.3.0、兼容版 6.4.1 均实测：歌词行数、标题、艺术家、播放进度与双栈回环 21771 正常。

### 资产校验
| 文件 | 大小 | SHA-256 |
| --- | --- | --- |
| `g2-lyrics-bridge-0.3.4.apk` | 25,043 字节 | `25A0AB49CB6D0C1A3258659AAB705DD39641A0BEEA2AD7A6C3454C134BB97C37` |
| `g2-md3-lyrics-0.3.4.ehpk` | 75,219 字节 | `279DD4A0C5CFE3C05012E3A501ACC356C69528570106891E038E2A830E7A1500` |
'@

$release = @{
    tag_name         = 'v0.3.4'
    name             = 'v0.3.4'
    body             = $body
    draft            = $false
    prerelease       = $false
    make_latest      = 'true'
} | ConvertTo-Json -Depth 5

$rel = Invoke-RestMethod -Method Post -Uri "https://api.github.com/repos/$repo/releases" `
    -Headers $headers -ContentType 'application/json; charset=utf-8' -Body ([System.Text.Encoding]::UTF8.GetBytes($release))
Write-Host ("release id: {0}  html: {1}" -f $rel.id, $rel.html_url)

# 3. Upload assets
$assets = @(
    @{ path = Join-Path $root 'outputs\g2-lyrics-bridge-0.3.4.apk'; name = 'g2-lyrics-bridge-0.3.4.apk' },
    @{ path = Join-Path $root 'outputs\g2-md3-lyrics-0.3.4.ehpk';  name = 'g2-md3-lyrics-0.3.4.ehpk' }
)
foreach ($a in $assets) {
    $bytes = [System.IO.File]::ReadAllBytes($a.path)
    $uri = "https://uploads.github.com/repos/$repo/releases/$($rel.id)/assets?name=$([Uri]::EscapeDataString($a.name))"
    $up = Invoke-RestMethod -Method Post -Uri $uri -Headers $headers `
        -ContentType 'application/octet-stream' -Body $bytes
    Write-Host ("uploaded: {0}  {1} bytes  {2}" -f $up.name, $up.size, $up.browser_download_url)
}
