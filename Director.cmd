@echo off
setlocal
chcp 65001 >nul
where py >nul 2>nul
if not errorlevel 1 (
    py -3 "%~dp0tools\director.py" --instance "%CD%" gui
) else (
    python "%~dp0tools\director.py" --instance "%CD%" gui
)
if errorlevel 1 pause
