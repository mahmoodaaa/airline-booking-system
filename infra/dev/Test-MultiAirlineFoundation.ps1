param(
    [string]$MavenRepository = '',
    [string]$Psql = 'C:\Program Files\PostgreSQL\17\bin\psql.exe'
)
$ErrorActionPreference = 'Stop'
$foundationRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
if (-not $MavenRepository) { $MavenRepository = Join-Path $foundationRoot 'target\foundation-m2' }
$foundationConfig = @{}
foreach ($foundationPath in @('services\flight-service\src\main\resources\application.properties',
        'services\flight-service\src\main\resources\application-local.properties')) {
    foreach ($foundationLine in Get-Content -LiteralPath (Join-Path $foundationRoot $foundationPath)) {
        if ($foundationLine -match '^\s*([^#!][^=]*?)\s*=(.*)$') {
            $foundationConfig[$matches[1].Trim()] = $matches[2].Trim()
        }
    }
}
if ($foundationConfig['spring.datasource.url'] -ne 'jdbc:postgresql://localhost:5432/flight_db' -or $foundationConfig['spring.datasource.username'] -ne 'postgres') {
    throw 'This local rehearsal expects the audited localhost:5432 server and postgres role.'
}
if (-not $foundationConfig['spring.datasource.password'] -or $foundationConfig['spring.datasource.password'] -match '^\$\{') {
    throw 'A resolved private local credential is required; no passwords are printed.'
}
$foundationPrevious = @{}
foreach ($foundationEnv in @('PGPASSWORD','PGOPTIONS','PGCONNECT_TIMEOUT','PGAPPNAME','FOUNDATION_TEST_DB_PASSWORD')) {
    $foundationPrevious[$foundationEnv] = [Environment]::GetEnvironmentVariable($foundationEnv,'Process')
}
$foundationRun = [DateTime]::UtcNow.ToString('yyyyMMddHHmmss') + '_' + [Guid]::NewGuid().ToString('N').Substring(0,6)
$foundationManifest = [ordered]@{Run=$foundationRun;Target='localhost:5432';Databases=@{};Status='created';DropsPerformed=$false}
try {
    $env:PGPASSWORD = $foundationConfig['spring.datasource.password']
    $env:FOUNDATION_TEST_DB_PASSWORD = $foundationConfig['spring.datasource.password']
    $env:PGOPTIONS = '-c statement_timeout=30000 -c lock_timeout=2000'
    $env:PGCONNECT_TIMEOUT = '5'
    $env:PGAPPNAME = 'foundation_isolated_rehearsal'
    foreach ($foundationService in @('flight','booking','payment')) {
        $foundationDatabase = $foundationService + '_foundation_test_' + $foundationRun
        if ($foundationDatabase -notmatch '^(flight|booking|payment)_foundation_test_[a-z0-9_]+$') { throw 'Invalid rehearsal name' }
        $foundationExists = "SELECT count(*) FROM pg_database WHERE datname='$foundationDatabase';" |
            & $Psql -X -w -q -A -t -v ON_ERROR_STOP=1 -h localhost -p 5432 -U postgres -d postgres
        if ($LASTEXITCODE -ne 0 -or $foundationExists.Trim() -ne '0') { throw 'Rehearsal name already exists or preflight failed; nothing is replaced' }
        "CREATE DATABASE `"$foundationDatabase`" OWNER postgres TEMPLATE template0;" |
            & $Psql -X -w -q -v ON_ERROR_STOP=1 -h localhost -p 5432 -U postgres -d postgres
        if ($LASTEXITCODE -ne 0) { throw 'Could not create isolated rehearsal database' }
        $foundationManifest.Databases[$foundationService] = $foundationDatabase
    }
    $foundationManifestPath = Join-Path $foundationRoot 'target\foundation-rehearsal-latest.json'
    $foundationManifest | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $foundationManifestPath -Encoding UTF8
    $foundationArgs = @('-o',"-Dmaven.repo.local=$MavenRepository",'-pl','services/flight-service','-am','verify',
        '-Dtest=*Test','-Dsurefire.failIfNoSpecifiedTests=false',
        "-Dfoundation.repository-root=$foundationRoot")
    foreach ($foundationService in @('flight','booking','payment')) {
        $foundationDatabase = $foundationManifest.Databases[$foundationService]
        $foundationArgs += "-Dfoundation.$foundationService.jdbc-url=jdbc:postgresql://localhost:5432/$foundationDatabase"
    }
    Push-Location $foundationRoot
    try {
        $foundationMavenPreference = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        & mvn @foundationArgs
        $foundationMavenExit = $LASTEXITCODE
        $ErrorActionPreference = $foundationMavenPreference
        if ($foundationMavenExit -ne 0) { throw 'Foundation rehearsals failed; disposable databases retained for inspection' }
        $foundationBookingUrl = 'jdbc:postgresql://localhost:5432/' + $foundationManifest.Databases['booking']
        $foundationBookingArgs = @('-o',"-Dmaven.repo.local=$MavenRepository",'-pl','services/booking-service','-am','verify',
            '-Dtest=*Test','-Dsurefire.failIfNoSpecifiedTests=false','-Dit.test=BookingAirlineSnapshotIT',
            '-Dfailsafe.failIfNoSpecifiedTests=false',"-Dfoundation.booking.jdbc-url=$foundationBookingUrl")
        $ErrorActionPreference = 'Continue'
        & mvn @foundationBookingArgs
        $foundationMavenExit = $LASTEXITCODE
        $ErrorActionPreference = $foundationMavenPreference
        if ($foundationMavenExit -ne 0) { throw 'Booking snapshot integration failed; rehearsal databases retained' }
    } finally { Pop-Location }
    $foundationManifest.Status = 'passed'
    $foundationManifest | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $foundationManifestPath -Encoding UTF8
    Write-Output ($foundationManifest | ConvertTo-Json -Depth 5)
} finally {
    foreach ($foundationEnv in $foundationPrevious.Keys) {
        [Environment]::SetEnvironmentVariable($foundationEnv,$foundationPrevious[$foundationEnv],'Process')
    }
}
# Deliberately no DROP DATABASE or cleanup: all rehearsal databases remain available for review.
