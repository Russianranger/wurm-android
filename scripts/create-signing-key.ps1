<#
.SYNOPSIS
Creates the permanent signing key of the Wurm Android app, on this computer only.

.DESCRIPTION
Run it once, ever. Windows 10 (version 1803 or newer) and 11 have everything it needs:
  powershell -ExecutionPolicy Bypass -File scripts\create-signing-key.ps1
Nothing is uploaded. See docs/SIGNING.md for what to do with the four files it creates.
#>
param([string]$Folder = (Join-Path ([Environment]::GetFolderPath('UserProfile')) 'wurm-signing-key'))
$ErrorActionPreference = 'Stop'

if (-not ('System.Security.Cryptography.X509Certificates.CertificateRequest' -as [type])) {
    throw 'This needs Windows 10 version 1803 or newer, or PowerShell 7.'
}
if (Test-Path -LiteralPath $Folder) {
    throw "$Folder already exists. The app needs the same key forever, so keep using the one in it. To really start over, choose another folder with -Folder."
}

# 40 letters and digits, so it can be pasted anywhere unchanged.
$alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789'
$random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$byte = New-Object 'System.Byte[]' 1
$password = ''
while ($password.Length -lt 40) {
    $random.GetBytes($byte)
    # Skipping the uneven tail keeps every character equally likely.
    if ($byte[0] -lt 256 - 256 % $alphabet.Length) { $password += $alphabet[$byte[0] % $alphabet.Length] }
}
$random.Dispose()

$rsa = [System.Security.Cryptography.RSA]::Create(4096)
$request = New-Object System.Security.Cryptography.X509Certificates.CertificateRequest -ArgumentList @(
    'CN=Wurm for Android', $rsa, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
    [System.Security.Cryptography.RSASignaturePadding]::Pkcs1)
$now = [DateTimeOffset]::UtcNow
$certificate = $request.CreateSelfSigned($now.AddDays(-1), $now.AddYears(50))
$key = $certificate.Export([System.Security.Cryptography.X509Certificates.X509ContentType]::Pfx, $password)
# A key that can't be opened again, or is weaker than asked for, must not become permanent.
$copy = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2 -ArgumentList @($key, $password)
if ($rsa.KeySize -ne 4096 -or -not $copy.HasPrivateKey -or $copy.Thumbprint -ne $certificate.Thumbprint) {
    throw 'The new key failed its check. Nothing was saved; please try again.'
}
$copy.Dispose()
$sha256 = [System.Security.Cryptography.SHA256]::Create()
$fingerprint = [BitConverter]::ToString($sha256.ComputeHash($certificate.RawData)).Replace('-', '').ToLowerInvariant()

[void](New-Item -ItemType Directory -Path $Folder)
$Folder = (Resolve-Path -LiteralPath $Folder).ProviderPath
[IO.File]::WriteAllBytes((Join-Path $Folder 'wurm-signing-key.p12'), $key)
[IO.File]::WriteAllText((Join-Path $Folder 'WURM_SIGNING_KEYSTORE.txt'), [Convert]::ToBase64String($key))
[IO.File]::WriteAllText((Join-Path $Folder 'WURM_SIGNING_PASSWORD.txt'), $password)
[IO.File]::WriteAllText((Join-Path $Folder 'certificate.sha256.txt'), $fingerprint)

Write-Host ''
Write-Host "Your permanent signing key is in $Folder"
Write-Host ''
Write-Host '1. Copy that whole folder to a second private place now, such as a password manager or USB stick.'
Write-Host '   Without it the installed app can never be updated again. Never share it or add it to the repository.'
Write-Host '2. On GitHub: Settings > Secrets and variables > Actions > New repository secret. Add these two,'
Write-Host '   each named like its file and containing exactly the text in it:'
Write-Host '     WURM_SIGNING_KEYSTORE'
Write-Host '     WURM_SIGNING_PASSWORD'
Write-Host '3. Add this line to signing/certificate.sha256 in the repository. It is public and safe to share:'
Write-Host "     $fingerprint"
