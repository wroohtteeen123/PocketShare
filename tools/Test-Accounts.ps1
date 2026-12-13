$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot -Parent)
$jars = Get-ChildItem '.gradle-build/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/2.0.21' -Recurse -Filter '*.jar' | Select-Object -ExpandProperty FullName
$cp = 'app/build/tmp/kotlin-classes/release;' + ($jars -join ';')
New-Item -ItemType Directory -Force build/account-tests | Out-Null
& 'C:\Program Files\Android\Android Studio\jbr\bin\javac.exe' -cp $cp -d build/account-tests tools/TestAccountPolicy.java
if ($LASTEXITCODE -ne 0) { throw 'Account tests did not compile' }
& 'C:\Program Files\Android\Android Studio\jbr\bin\java.exe' -cp "build/account-tests;$cp" TestAccountPolicy
if ($LASTEXITCODE -ne 0) { throw 'Account policy tests failed' }
