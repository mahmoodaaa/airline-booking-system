$ErrorActionPreference = 'Stop'

# New infrastructure only. Existing files are NEVER overwritten or rotated here.
$secretDirectory = Join-Path $PSScriptRoot '.secrets'
New-Item -ItemType Directory -Path $secretDirectory -Force | Out-Null
$generator = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try {
    foreach ($service in @('auth', 'flight', 'booking', 'payment', 'notification')) {
        $secretPath = Join-Path $secretDirectory ($service + '_db_password.txt')
        if (-not (Test-Path -LiteralPath $secretPath)) {
            $bytes = New-Object byte[] 32
            $generator.GetBytes($bytes)
            $password = [BitConverter]::ToString($bytes).Replace('-', '').ToLowerInvariant()
            [System.IO.File]::WriteAllText($secretPath, $password, [System.Text.UTF8Encoding]::new($false))
        }
    }
} finally {
    $generator.Dispose()
}
Write-Host 'Local database password files are ready; existing files were preserved. Values are not printed.'
