# Everything around a release. The run configurations (.run) use it. The same file is in ts3jbridge, ts3jbridge-modules and ts3jbridge-shadow.
#
#   tools\release.ps1 sign      signs the jars that were built here with your own key and puts them into release\
#   tools\release.ps1 publish   asks for a version and sends its tag to GitHub, which builds, signs and publishes everything.
#                               Only needed for a number of your own, such as 0.2.0: a push to main with changed code gets the next one by itself
#   tools\release.ps1 zip       fetches the newest published releases and packs one zip for friends, Windows and Linux together
#   tools\release.ps1 clean     deletes what was built here: target, build and release. Nothing else.
param([Parameter(Mandatory = $true)][ValidateSet('sign', 'publish', 'zip', 'clean')][string]$What, [string]$Version)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue' # it makes downloads many times slower
$root = Split-Path $PSScriptRoot
$name = Split-Path $root -Leaf
$owner = 'ozanaaslan'
Add-Type -AssemblyName System.Windows.Forms, System.Drawing, System.IO.Compression.FileSystem
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

function Stop-With([string]$text) {
    Write-Host $text -ForegroundColor Red
    exit 1
}

# A small window: run configurations have no console to type into.
function Read-Window([string]$text, [string]$value, [switch]$Secret) {
    $f = New-Object Windows.Forms.Form -Property @{ Text = $name; ClientSize = '400,110'; StartPosition = 'CenterScreen'; FormBorderStyle = 'FixedDialog'; TopMost = $true; MaximizeBox = $false; MinimizeBox = $false }
    $l = New-Object Windows.Forms.Label -Property @{ Text = $text; Location = '12,12'; Size = '376,20' }
    $t = New-Object Windows.Forms.TextBox -Property @{ Text = $value; Location = '12,36'; Width = 376; UseSystemPasswordChar = [bool]$Secret }
    $ok = New-Object Windows.Forms.Button -Property @{ Text = 'OK'; Location = '232,74'; DialogResult = 'OK' }
    $no = New-Object Windows.Forms.Button -Property @{ Text = 'Cancel'; Location = '313,74'; DialogResult = 'Cancel' }
    $f.Controls.AddRange(@($l, $t, $ok, $no)); $f.AcceptButton = $ok; $f.CancelButton = $no
    if ($f.ShowDialog() -ne 'OK' -or -not $t.Text) { Stop-With 'Cancelled. Nothing was changed.' }
    $t.Text
}

function Find-Java {
    foreach ($w in @($env:JAVA_HOME, "$env:ProgramFiles\Java\jdk-25*", "$env:ProgramFiles\Eclipse Adoptium\jdk-25*", "$env:USERPROFILE\.jdks\*25*") | Where-Object { $_ }) {
        $j = Get-Item "$w\bin\java.exe" -ErrorAction SilentlyContinue | Select-Object -Last 1
        if ($j) { return $j.FullName }
    }
    Stop-With 'No JDK 25 found. Install one, or set JAVA_HOME.'
}

# Never deletes a folder that Git keeps files of.
function Remove-Built([string]$folder) {
    if (-not (Test-Path $folder)) { return }
    if (& git -C $root ls-files -- $folder) { Write-Host "  kept $folder, Git has files of it"; return }
    Remove-Item $folder -Recurse -Force
    Write-Host "  deleted $($folder.Substring($root.Length + 1))"
}

function Save-Release([string]$repo, [string]$to, [string]$wanted) {
    $r = Invoke-RestMethod "https://api.github.com/repos/$owner/$repo/releases/latest" -Headers @{ 'User-Agent' = 'ts3jbridge-tools' }
    Write-Host "$repo $($r.tag_name)"
    New-Item -ItemType Directory -Force $to | Out-Null
    $sums = (New-Object Net.WebClient).DownloadString(($r.assets | Where-Object name -eq 'SHA256SUMS.txt').browser_download_url)
    foreach ($a in $r.assets | Where-Object { $_.name -match $wanted }) {
        Write-Host "  $($a.name)"
        Invoke-WebRequest $a.browser_download_url -OutFile "$to\$($a.name)" -UseBasicParsing
        if ($sums -notmatch "(?im)^$((Get-FileHash "$to\$($a.name)").Hash)\s+\*?(\./)?$([regex]::Escape($a.name))\s*$") { Stop-With "$($a.name) arrived damaged." }
    }
    $r.tag_name
}

switch ($What) {
    'clean' {
        Get-ChildItem $root -Recurse -Depth 3 -Filter pom.xml -File | ForEach-Object { Remove-Built (Join-Path $_.DirectoryName 'target') }
        foreach ($f in 'build', 'release') { Remove-Built (Join-Path $root $f) }
        Write-Host 'Clean. Sources, settings, keys and TeamSpeak were not touched.' -ForegroundColor Green
    }
    'sign' {
        $key = "$env:USERPROFILE\.ts3jbridge\author.p12"
        if (-not (Test-Path $key)) { Stop-With "There is no key in $key. The project ts3jbridge-starter makes one: 4 Make my signing key." }
        $tool = @("$PSScriptRoot\Release.java", "$(Split-Path $root)\ts3jbridge\tools\Release.java") | Where-Object { Test-Path $_ } | Select-Object -First 1
        if (-not $tool) { Stop-With 'tools\Release.java is missing. Put the project ts3jbridge next to this folder.' }
        $jars = Get-ChildItem $root -Recurse -Depth 3 -Filter *.jar -File | Where-Object { $_.Directory.Name -eq 'target' } | Where-Object {
            $z = [IO.Compression.ZipFile]::OpenRead($_.FullName); try { $z.GetEntry('module.json') } finally { $z.Dispose() } }
        if (-not $jars) { Stop-With 'There are no modules yet. Build them first.' }
        $java = Find-Java
        $env:TS3JBRIDGE_KEY_PASSWORD = Read-Window 'Password of your signing key' '' -Secret
        New-Item -ItemType Directory -Force "$root\release" | Out-Null
        foreach ($j in $jars) {
            Copy-Item $j.FullName "$root\release" -Force
            & $java $tool "$root\release\$($j.Name)" --key $key
            if ($LASTEXITCODE -ne 0) { Stop-With "$($j.Name) could not be signed. Is the password right?" }
        }
        Write-Host "Signed, in $root\release" -ForegroundColor Green
    }
    'publish' {
        if (& git -C $root status --porcelain --untracked-files=no) { Stop-With 'There are changes that are not committed. Commit them first.' }
        & git -C $root fetch -q --tags origin
        $last = & git -C $root tag --list 'v*' --sort=-v:refname | Select-Object -First 1
        $next = if ($last -match '^v(\d+)\.(\d+)\.(\d+)$') { "$($Matches[1]).$($Matches[2]).$([int]$Matches[3] + 1)" } else { '0.1.0' }
        if (-not $Version) { $Version = Read-Window "New version of $name (now $last). OK makes it public." $next }
        if ($Version -notmatch '^\d+\.\d+\.\d+$') { Stop-With 'A version looks like 1.2.3.' }
        if (& git -C $root tag --list "v$Version") { Stop-With "Version $Version exists already." }
        & git -C $root tag "v$Version"
        & git -C $root push --atomic origin HEAD:main "v$Version" # together, or GitHub would give main a number of its own
        if ($LASTEXITCODE -ne 0) { & git -C $root tag -d "v$Version"; Stop-With 'GitHub did not take it, see above. Nothing was published.' }
        Write-Host "GitHub builds version $Version now and publishes it after about 10 minutes: https://github.com/$owner/$name/actions" -ForegroundColor Green
    }
    'zip' {
        $work = Join-Path ([IO.Path]::GetTempPath()) "ts3jbridge-zip-$PID"
        $top = "$work\ts3jbridge"
        try {
            $v = Save-Release 'ts3jbridge' "$top\1-Plugin" '-(win64|linux_amd64)\.ts3_plugin$'
            Save-Release 'ts3jbridge' "$top\2-Module\Beide" '^effects\.jar$' | Out-Null
            Save-Release 'ts3jbridge-modules' "$top\2-Module\Beide" '\.jar$' | Out-Null
            Save-Release 'ts3jbridge-shadow' "$top\2-Module\Beide" '^shadow\.jar$' | Out-Null
            foreach ($s in 'windows', 'linux') {
                $d = New-Item -ItemType Directory -Force "$top\2-Module\Nur-$s"
                Get-ChildItem "$top\2-Module\Beide\*-$s.jar" | ForEach-Object { Move-Item $_.FullName (Join-Path $d ($_.Name -replace "-$s", '')) }
            }
            Copy-Item "$PSScriptRoot\LIESMICH.txt" $top
            New-Item -ItemType Directory -Force "$root\release" | Out-Null
            $zip = "$root\release\ts3jbridge-$($v | Select-Object -Last 1)-Windows-und-Linux.zip"
            if (Test-Path $zip) { Remove-Item $zip }
            & tar.exe -a -c -f $zip -C $work ts3jbridge # Windows PowerShell writes zips that Linux cannot read well
            if ($LASTEXITCODE -ne 0) { Stop-With 'The zip could not be written.' }
            Write-Host ("{0}, {1:n0} MB" -f $zip, ((Get-Item $zip).Length / 1MB)) -ForegroundColor Green
        } finally {
            if (Test-Path $work) { Remove-Item $work -Recurse -Force }
        }
    }
}
exit 0
