@echo off
chcp 936 >nul
title 局域网互传
cd /d "%~dp0"

if exist "dist\LanShare.exe" (
  start "" "dist\LanShare.exe" %*
  exit /b 0
)

where python >nul 2>nul
if errorlevel 1 (
  echo.
  echo  [错误] 未找到 Python，也没有打包好的 dist\LanShare.exe。
  echo  请安装 Python 3.8 及以上版本，安装时勾选 "Add python.exe to PATH"。
  echo  下载地址: https://www.python.org/downloads/
  echo.
  pause
  exit /b 1
)

python server.py %*
echo.
echo 服务已停止。
pause
