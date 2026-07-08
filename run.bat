@echo off
setlocal

echo ============================================
echo  MemoryCompilerDemo - Build and Run
echo ============================================
echo.

echo [1/2] Compiling MemoryCompilerDemo.java ...
javac MemoryCompilerDemo.java

if errorlevel 1 (
    echo.
    echo ============================================
    echo  COMPILE FAILED - see errors above
    echo ============================================
    goto :wait
)

echo Compile OK.
echo.
echo [2/2] Running MemoryCompilerDemo ...
echo ----------------------------------------------
java MemoryCompilerDemo
echo ----------------------------------------------
echo Program exited.

:wait
echo.
echo Press Enter to close this window...
pause >nul

endlocal
