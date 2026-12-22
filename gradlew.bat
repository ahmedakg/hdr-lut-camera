@rem Gradle launcher for this project (Windows).
@rem Downloads Gradle 8.9 into the Gradle user home on first use, then runs it.
@echo off
setlocal
if "%GRADLE_VERSION%"=="" set GRADLE_VERSION=8.9
if "%GRADLE_USER_HOME%"=="" set GRADLE_USER_HOME=%USERPROFILE%\.gradle
set "DIST_DIR=%GRADLE_USER_HOME%\hdr-lut-camera-gradle"
set "GRADLE_BAT=%DIST_DIR%\gradle-%GRADLE_VERSION%\bin\gradle.bat"

if exist "%GRADLE_BAT%" goto run
if not exist "%DIST_DIR%" mkdir "%DIST_DIR%"
echo Downloading Gradle %GRADLE_VERSION% into %DIST_DIR% ...
powershell -NoProfile -ExecutionPolicy Bypass -Command "Invoke-WebRequest -UseBasicParsing -Uri 'https://services.gradle.org/distributions/gradle-%GRADLE_VERSION%-bin.zip' -OutFile '%DIST_DIR%\gradle-%GRADLE_VERSION%-bin.zip'; Expand-Archive -Path '%DIST_DIR%\gradle-%GRADLE_VERSION%-bin.zip' -DestinationPath '%DIST_DIR%' -Force"
if errorlevel 1 goto fail
del "%DIST_DIR%\gradle-%GRADLE_VERSION%-bin.zip" >nul 2>&1

:run
call "%GRADLE_BAT%" %*
exit /b %ERRORLEVEL%

:fail
echo ERROR: Could not download or unpack Gradle %GRADLE_VERSION%. Check your internet connection.
exit /b 1
