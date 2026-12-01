# Windows 构建入口，参数与 build.py 一致。
$ErrorActionPreference = "Stop"
& python "$PSScriptRoot\build.py" @args
exit $LASTEXITCODE
