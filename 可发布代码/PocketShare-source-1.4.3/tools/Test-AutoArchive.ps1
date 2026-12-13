$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot -Parent)
$deps = @('org.tukaani/xz/1.10', 'org.apache.commons/commons-compress/1.28.0', 'commons-io/commons-io/2.20.0', 'org.apache.commons/commons-lang3/3.18.0', 'commons-codec/commons-codec/1.19.0', 'org.jetbrains.kotlin/kotlin-stdlib/2.0.21')
$jars = foreach ($dep in $deps) { Get-ChildItem ".gradle-build/caches/modules-2/files-2.1/$dep" -Recurse -Filter '*.jar' | Select-Object -ExpandProperty FullName }
$cp = 'app/build/tmp/kotlin-classes/release;' + ($jars -join ';')
New-Item -ItemType Directory -Force build/archive-tests | Out-Null
& 'C:\Program Files\Android\Android Studio\jbr\bin\javac.exe' -cp $cp -d build/archive-tests tools/TestAutoArchive.java
if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed' }
& 'C:\Program Files\Android\Android Studio\jbr\bin\java.exe' -cp "build/archive-tests;$cp" TestAutoArchive
if ($LASTEXITCODE -ne 0) { throw 'Archive tests failed' }
