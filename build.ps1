param(
    [string]$GameDir = $(if($env:MC_GAME_DIR){$env:MC_GAME_DIR}else{"$env:APPDATA\.minecraft"}),
    [string]$JdkBin = "C:\Program Files\Java\jdk-17.0.1\bin"
)

$ErrorActionPreference = "Stop"
$Root = $PSScriptRoot
$Javac = Join-Path $JdkBin "javac.exe"
$Java = Join-Path $JdkBin "java.exe"
$JarTool = Join-Path $JdkBin "jar.exe"

$McJar = Get-ChildItem -LiteralPath (Join-Path $GameDir ".fabric\remappedJars") -Recurse -Filter "client-intermediary.jar" -ErrorAction SilentlyContinue | Select-Object -Last 1 -ExpandProperty FullName
$ModsDir = Join-Path $GameDir "mods"
$FabJars = Get-ChildItem -LiteralPath (Join-Path $GameDir ".fabric\processedMods") -Filter "fabric-*.jar" | ForEach-Object { $_.FullName }
$LoaderJar = Get-ChildItem -Path "D:\mc\PCL全版本\.minecraft\libraries\net\fabricmc\fabric-loader" -Recurse -Filter "fabric-loader-*.jar" | Sort-Object Name | Select-Object -Last 1 -ExpandProperty FullName
$ModMenuJar = Get-ChildItem -LiteralPath $ModsDir -File | Where-Object { $_.Name -like "*modmenu*.jar" } | Select-Object -First 1 -ExpandProperty FullName
$CnHubJar = "$PSScriptRoot\..\mc-cn-hub\build\libs\mc-cn-hub-shell.jar"

$GsonJar = "D:\mc\PCL全版本\.minecraft\libraries\com\google\code\gson\gson\2.10.1\gson-2.10.1.jar"
$GuavaJar = "D:\mc\PCL全版本\.minecraft\libraries\com\google\guava\guava\32.1.2-jre\guava-32.1.2-jre.jar"
$Slf4jJar = "D:\mc\PCL全版本\.minecraft\libraries\org\slf4j\slf4j-api\2.0.7\slf4j-api-2.0.7.jar"
$JomlJar = "D:\mc\PCL全版本\.minecraft\libraries\org\joml\joml\1.10.5\joml-1.10.5.jar"
$BrigadierJar = "D:\mc\PCL全版本\.minecraft\libraries\com\mojang\brigadier\1.2.9\brigadier-1.2.9.jar"
$AuthlibJar = "D:\mc\PCL全版本\.minecraft\libraries\com\mojang\authlib\6.0.52\authlib-6.0.52.jar"
$LwjglGlfwJar = "D:\mc\PCL全版本\.minecraft\libraries\org\lwjgl\lwjgl-glfw\3.3.2\lwjgl-glfw-3.3.2.jar"
$NettyBufJar = "D:\mc\PCL全版本\.minecraft\libraries\io\netty\netty-buffer\4.1.97.Final\netty-buffer-4.1.97.Final.jar"
$NettyCommonJar = "D:\mc\PCL全版本\.minecraft\libraries\io\netty\netty-common\4.1.97.Final\netty-common-4.1.97.Final.jar"
$NettyTransportJar = "D:\mc\PCL全版本\.minecraft\libraries\io\netty\netty-transport\4.1.97.Final\netty-transport-4.1.97.Final.jar"
$NettyHandlerJar = "D:\mc\PCL全版本\.minecraft\libraries\io\netty\netty-handler\4.1.97.Final\netty-handler-4.1.97.Final.jar"
$NettyCodecJar = "D:\mc\PCL全版本\.minecraft\libraries\io\netty\netty-codec\4.1.97.Final\netty-codec-4.1.97.Final.jar"
$MixinJar = Get-ChildItem -Path "D:\mc\PCL全版本\.minecraft\libraries\net\fabricmc\sponge-mixin" -Recurse -Filter "sponge-mixin-*.jar" | Sort-Object Name | Select-Object -Last 1 -ExpandProperty FullName

$CpList = @($CnHubJar, $McJar, $LoaderJar, $ModMenuJar, $GsonJar, $GuavaJar, $Slf4jJar, $JomlJar, $BrigadierJar, $AuthlibJar, $LwjglGlfwJar, $NettyBufJar, $NettyCommonJar, $NettyTransportJar, $NettyHandlerJar, $NettyCodecJar, $MixinJar) + $FabJars
$Cp = ($CpList | Where-Object { $_ -and (Test-Path -LiteralPath $_) }) -join ";"

$BuildDir = Join-Path $Root "build\classes"
$DistDir = Join-Path $Root "dist"
Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $BuildDir
New-Item -ItemType Directory -Force -Path $BuildDir, $DistDir | Out-Null

$Sources = @(Get-ChildItem -Path (Join-Path $Root "src\main\java") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
if ($Sources.Count -eq 0) { throw "No Java sources found." }

& $Javac -encoding UTF-8 -source 17 -target 17 -proc:none -cp $Cp -d $BuildDir $Sources
if ($LASTEXITCODE -ne 0) { throw "ModSync javac failed." }

Copy-Item -Recurse -Force (Join-Path $Root "src\main\resources\*") $BuildDir

$MetaInf = Join-Path $BuildDir "META-INF"
New-Item -ItemType Directory -Force -Path $MetaInf | Out-Null
$ManifestPath = Join-Path $MetaInf "MANIFEST.MF"
[System.IO.File]::WriteAllText($ManifestPath, "Manifest-Version: 1.0`r`nMain-Class: com.modsync.StandaloneHostMain`r`n", [System.Text.UTF8Encoding]::new($false))

$OutJar = Join-Path $DistDir "mc-mod-sync-1.0.0.jar"
Push-Location $BuildDir
& $JarTool cfm $OutJar $ManifestPath .
Pop-Location
if ($LASTEXITCODE -ne 0) { throw "ModSync jar packaging failed." }

# Install into local host game mods/ (ONLY when javaw is closed so we never corrupt an open game's JAR index!)
$ModsTarget = Join-Path $ModsDir "mc-mod-sync-1.0.0.jar"
$mcProc = Get-Process -Name "javaw" -ErrorAction SilentlyContinue
if ($mcProc) {
    Write-Warning "Minecraft (javaw PID $($mcProc.Id -join ',')) is running! Skipped overwriting $ModsTarget to avoid ZipException; dist JAR & friend bundle are updated."
} else {
    try {
        Copy-Item -Force $OutJar $ModsTarget
        Write-Host "Installed mod JAR -> $ModsTarget"
    } catch {
        Write-Warning "Could not overwrite ${ModsTarget}: $($_.Exception.Message)"
    }
}

# Initialize local host config as HOST if not already created
$HostCfgDir = Join-Path $GameDir "config\mc-mod-sync"
$HostCfgPath = Join-Path $HostCfgDir "config.json"
if (-not (Test-Path $HostCfgPath)) {
    New-Item -ItemType Directory -Force -Path $HostCfgDir | Out-Null
    $hostJson = @'
{
  "role": "HOST",
  "hostAddress": "",
  "syncPort": 25565,
  "syncToken": "",
  "connectTimeoutMs": 3000,
  "readTimeoutMs": 20000,
  "enableInGameHotPush": true,
  "backupRemovedMods": true,
  "hostIgnorePatterns": [
    "*replaymod*",
    "*Axiom*",
    "*bbs*",
    "*.disabled",
    "*.bak*",
    "_backup_*"
  ],
  "clientWhitelistPatterns": [
    "*journeymap*",
    "*iris*",
    "*sodium*",
    "*indium*",
    "*bbs*",
    "*replaymod*",
    "*axiom*"
  ],
  "syncHotModules": [
    {
      "id": "mc_1000ai_hunt",
      "relativePath": "config/mc-1000ai-hunt/hot.jar",
      "reloadClass": "com.aihunt.shell.AiHuntAgent",
      "reloadMethod": "loadFromPathOrDefault",
      "reloadArgType": "SINGLE_NULL_STRING"
    },
    {
      "id": "mc_prop_hunt",
      "relativePath": "config/mc-prop-hunt/hot.jar",
      "reloadClass": "com.prophunt.shell.PropHuntBridge",
      "reloadMethod": "loadHotJar",
      "reloadArgType": "PATH_AND_REASON"
    }
  ]
}
'@
    [System.IO.File]::WriteAllText($HostCfgPath, $hostJson, [System.Text.UTF8Encoding]::new($false))
    Write-Host "Initialized HOST config -> $HostCfgPath"
}

# Create standalone desktop host launcher bat
$BatPath = Join-Path $DistDir "启动独立同步服务端.bat"
$BatContent = "@echo off`r`nchcp 65001 >nul`r`n`"$Java`" -cp `"$OutJar;$GsonJar`" com.modsync.StandaloneHostMain --gameDir `"$GameDir`"`r`npause`r`n"
[System.IO.File]::WriteAllText($BatPath, $BatContent, [System.Text.UTF8Encoding]::new($false))

# Create friend client bundle folder
$FriendPkg = Join-Path $DistDir "给朋友的客户端模组包"
$FriendMods = Join-Path $FriendPkg "mods"
$FriendCfgDir = Join-Path $FriendPkg "config\mc-mod-sync"
New-Item -ItemType Directory -Force -Path $FriendMods, $FriendCfgDir | Out-Null
Copy-Item -Force $OutJar (Join-Path $FriendMods "mc-mod-sync-1.0.0.jar")
$FriendCfgJson = @'
{
  "role": "CLIENT",
  "hostAddress": "",
  "syncPort": 25565,
  "syncToken": "",
  "connectTimeoutMs": 3000,
  "readTimeoutMs": 20000,
  "enableInGameHotPush": true,
  "backupRemovedMods": true,
  "hostIgnorePatterns": [],
  "clientWhitelistPatterns": [
    "*journeymap*",
    "*iris*",
    "*sodium*",
    "*indium*",
    "*bbs*",
    "*replaymod*",
    "*axiom*"
  ],
  "syncHotModules": []
}
'@
[System.IO.File]::WriteAllText((Join-Path $FriendCfgDir "config.json"), $FriendCfgJson, [System.Text.UTF8Encoding]::new($false))
$ReadmeTxt = @"
给朋友的安装说明（仅需一次）：
1. 把本文件夹里的 mods\mc-mod-sync-1.0.0.jar 和 config 文件夹整体复制到你自己的 .minecraft 版本目录下合并覆盖。
2. 用记事本打开 config\mc-mod-sync\config.json，把 "hostAddress" 改成房主的虚拟局域网 IP（也可以不改，先启动进游戏按 F8 或输入 /modsync 在界面里填 IP 保存）。
3. 以后每次启动游戏都会自动向房主同步最新模组！若只有热更包变化直接秒进；若房主增删改了普通模组，下载完会自动帮你重启一次生效。
"@
[System.IO.File]::WriteAllText((Join-Path $FriendPkg "使用说明.txt"), $ReadmeTxt, [System.Text.UTF8Encoding]::new($false))

Write-Host "Built ModSync JAR -> $OutJar"
Write-Host "Created standalone host launcher -> $BatPath"
Write-Host "Created friend bundle -> $FriendPkg"
