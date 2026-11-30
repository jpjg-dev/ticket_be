<#
.SYNOPSIS
  Flyway 이력 통합(squash) 전후 스키마·마이그레이션 데이터가 같은지 검증한다.

.DESCRIPTION
  통합 전 커밋의 src/main/resources/db/migration 을 git 에서 임시 폴더로 꺼낸 뒤,
  FlywaySquashEquivalenceTest 를 실행해 legacy 체인과 현재 마이그레이션을 각각 빈 DB 에 적용하고 카탈로그를 비교한다.
  Docker(Testcontainers)가 필요하다. 결과: build/reports/flyway-squash/ (catalog 덤프, diff.txt, pg_dump 스키마).

.PARAMETER LegacyRef
  통합 전 마이그레이션이 있는 커밋. 기본값은 통합 직전 dev(5ea6e7b).

.EXAMPLE
  ./scripts/verify-flyway-squash.ps1
#>
param(
    [string]$LegacyRef = '5ea6e7b'
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$legacyDir = Join-Path ([System.IO.Path]::GetTempPath()) "ticket-be-legacy-migrations-$LegacyRef"

if (Test-Path $legacyDir) { Remove-Item -Recurse -Force $legacyDir }
New-Item -ItemType Directory -Force $legacyDir | Out-Null

Push-Location $repoRoot
try {
    $archive = Join-Path $legacyDir 'migrations.tar'
    git archive --format=tar -o $archive $LegacyRef src/main/resources/db/migration
    if ($LASTEXITCODE -ne 0) { throw "git archive 실패: $LegacyRef" }
    tar -xf $archive -C $legacyDir
    Remove-Item $archive

    $env:FLYWAY_LEGACY_LOCATION = Join-Path $legacyDir 'src/main/resources/db/migration'
    & .\gradlew.bat test --tests 'com.jipi.ticket_ledger.support.FlywaySquashEquivalenceTest' --console=plain
    $code = $LASTEXITCODE
    Write-Host ''
    Get-Content (Join-Path $repoRoot 'build/reports/flyway-squash/diff.txt') -ErrorAction SilentlyContinue
    exit $code
}
finally {
    Remove-Item Env:FLYWAY_LEGACY_LOCATION -ErrorAction SilentlyContinue
    Pop-Location
}
