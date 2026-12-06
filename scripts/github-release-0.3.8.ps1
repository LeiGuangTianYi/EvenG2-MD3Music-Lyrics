$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$git  = 'C:\Program Files\Git\cmd\git.exe'
$repo = 'LeiGuangTianYi/EvenG2-MD3Music-Lyrics'

$credInput = "protocol=https`nhost=github.com`n`n"
$cred = $credInput | & $git -C $root credential fill
$token = ($cred | Where-Object { $_ -match '^password=' }) -replace '^password=', ''
if (-not $token) { throw 'no token from credential helper' }

$headers = @{
    Authorization = "Bearer $token"
    Accept        = 'application/vnd.github+json'
    'X-GitHub-Api-Version' = '2022-11-28'
}

$body = @'
## v0.3.8

### 新增
- 新增 **酷狗概念版**（`com.kugou.android.lite` 3.0.0）歌词来源，与 MD3Music、网易云音乐共用同一个模块与同一个插件。

### 实现要点
- 酷狗不把 LRC 交给上层：它自己解密 `krc` 二进制再填进 `com.kugou.framework.lyric.LyricData`（字段被 R8 混淆成 `c`/`d`/`e`/`f`/`g`，但类型没变）。模块挂该模型的无参 getter，用「下一行起点 = 本行终点」重建时间轴。
- 酷狗一首歌横跨三个进程（歌词在 `.message`、MediaSession 在 `.support`、UI 在主进程），而 21771 端口只能被一个进程占用。现在每个进程都把自己那部分用回环 HTTP 推给端口持有者（新增 `/v1/playback`、`/v1/lyrics-forward`），不管谁抢到端口，插件拿到的都是完整数据。

### 验证
- 真机（小米 17 Ultra / Android 16 / SukiSU + LSPosed）酷狗概念版 3.0.0 实测：`/v1/lyrics` 返回 46~67 行，歌名歌手时长正确（如「人生处处是悲伤 — 李英」4:44、「追风吧少年 — 白晨阳」2:58），插件页显示「已连通（酷狗概念版）… 已推送到眼镜（rows3+border）」。
- 插件 0.3.8 单测 27/27 通过。

### 资产校验
| 文件 | 大小 | SHA-256 |
| --- | --- | --- |
| `g2-lyrics-bridge-0.3.8.apk` | 37,331 字节 | `C288A3BC27508F14014CF6760D40B4FA086D2DD6B417FCC5B300A84E41063180` |
| `g2-md3-lyrics-0.3.8.ehpk` | 79,595 字节 | `34AF5E91E91459B994D7B87DDB6E1BAECB96AE80E2663478CE202E0D155933CC` |
'@

$release = @{
    tag_name         = 'v0.3.8'
    name             = 'v0.3.8'
    body             = $body
    draft            = $false
    prerelease       = $false
    make_latest      = 'true'
} | ConvertTo-Json -Depth 5

$rel = Invoke-RestMethod -Method Post -Uri "https://api.github.com/repos/$repo/releases" `
    -Headers $headers -ContentType 'application/json; charset=utf-8' -Body ([System.Text.Encoding]::UTF8.GetBytes($release))
Write-Host ("release id: {0}  html: {1}" -f $rel.id, $rel.html_url)

$assets = @(
    @{ path = Join-Path $root 'outputs\g2-lyrics-bridge-0.3.8.apk'; name = 'g2-lyrics-bridge-0.3.8.apk' },
    @{ path = Join-Path $root 'outputs\g2-md3-lyrics-0.3.8.ehpk';  name = 'g2-md3-lyrics-0.3.8.ehpk' }
)
foreach ($a in $assets) {
    $bytes = [System.IO.File]::ReadAllBytes($a.path)
    $uri = "https://uploads.github.com/repos/$repo/releases/$($rel.id)/assets?name=$([Uri]::EscapeDataString($a.name))"
    $up = Invoke-RestMethod -Method Post -Uri $uri -Headers $headers `
        -ContentType 'application/octet-stream' -Body $bytes
    Write-Host ("uploaded: {0}  {1} bytes  {2}" -f $up.name, $up.size, $up.browser_download_url)
}