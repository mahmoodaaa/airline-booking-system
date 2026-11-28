param([string]$EnvFile)

$ErrorActionPreference = 'Stop'
$composeArgs = @('compose', '-f', (Join-Path $PSScriptRoot 'compose.yml'))
if ($EnvFile) {
    $composeArgs += @('--env-file', (Resolve-Path -LiteralPath $EnvFile).Path)
}

foreach ($topic in @('booking.events.v1', 'payment.events.v1')) {
    & docker @composeArgs exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --create --if-not-exists --topic $topic --partitions 3 --replication-factor 1
    if ($LASTEXITCODE -ne 0) { throw "Could not provision $topic" }
    $description = & docker @composeArgs exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --describe --topic $topic
    if ($LASTEXITCODE -ne 0) { throw "Could not inspect $topic" }
    if (($description -join "`n") -notmatch 'PartitionCount:\s+3\s+ReplicationFactor:\s+1') {
        throw "Existing $topic differs from the development configuration. Review manually; no partitions or existing records were changed."
    }
    $description
}
