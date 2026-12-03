<?php
// holiday.php
// Lokalni loader: db/holidays_me.json -> Postgres
// Usage: php src/api/holiday.php
// Expectations: .env u korijenu projekta s DB_* varijablama i opcionalno HOLIDAY_FILE

// ---- helper: read .env iz korijena projekta (bez eksternih biblioteka) ----
function read_env_from_parent(): array {
    $envPath = __DIR__ . '/../../.env';
    if (!file_exists($envPath)) {
        throw new RuntimeException(".env not found at $envPath");
    }
    $lines = file($envPath, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES);
    $env = [];
    foreach ($lines as $line) {
        $line = trim($line);
        if ($line === '' || $line[0] === '#') continue;
        if (strpos($line, '=') === false) continue;
        list($k, $v) = explode('=', $line, 2);
        $k = trim($k);
        $v = trim($v);
        $v = trim($v, "\"'");
        $env[$k] = $v;
    }
    return $env;
}

// ---- connect PDO Postgres koristeći .env postavke ----
function pdo_connect(array $env): PDO {
    if (!isset($env['DB_HOST'], $env['DB_PORT'], $env['DB_NAME'], $env['DB_USER'], $env['DB_PASS'])) {
        throw new RuntimeException("Nedostaju DB_* varijable u .env");
    }

    $sslmode = $env['DB_SSLMODE'] ?? '';
    $dsnParts = [
        'host=' . $env['DB_HOST'],
        'port=' . $env['DB_PORT'],
        'dbname=' . $env['DB_NAME'],
    ];

    if ($sslmode !== '') {
        $dsnParts[] = 'sslmode=' . $sslmode;
        if (strpos($sslmode, 'verify') === 0 && !empty($env['DB_SSLROOTCERT'])) {
            $dsnParts[] = 'sslrootcert=' . $env['DB_SSLROOTCERT'];
        }
    }

    $dsn = 'pgsql:' . implode(';', $dsnParts);

    try {
        $pdo = new PDO($dsn, $env['DB_USER'], $env['DB_PASS'], [
            PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION,
            PDO::ATTR_DEFAULT_FETCH_MODE => PDO::FETCH_ASSOC,
        ]);
    } catch (PDOException $e) {
        echo "Greska pri konekciji: " . $e->getMessage() . PHP_EOL;
        exit(1);
    }
    return $pdo;
}

// ---- ucitaj praznike iz lokalnog JSON fajla ----
function read_holidays_from_file(string $path): array {
    if (!is_readable($path)) {
        throw new RuntimeException("Fajl s praznicima nije pronađen: $path");
    }
    $raw = file_get_contents($path);
    $data = json_decode($raw, true);
    if (!is_array($data)) {
        throw new RuntimeException("Neispravan JSON u $path");
    }
    return $data;
}

// ---- main ----
try {
    $env = read_env_from_parent();
} catch (Exception $e) {
    echo "Ne mogu citati .env: " . $e->getMessage() . PHP_EOL;
    exit(1);
}

$projectRoot = dirname(__DIR__, 2);
$holidayFile = $env['HOLIDAY_FILE'] ?? 'db/holidays_me.json';
if (!preg_match('~^([a-zA-Z]:[\\\\/]|[\\\\/])~', $holidayFile)) {
    $holidayFile = $projectRoot . '/' . $holidayFile;
}

try {
    $holidays = read_holidays_from_file($holidayFile);
} catch (Exception $e) {
    echo $e->getMessage() . PHP_EOL;
    exit(1);
}

$pdo = pdo_connect($env);

// Kreiraj tabelu ako ne postoji (minimalno) i jedinstveni index na (date,name) da ON CONFLICT radi.
$pdo->exec("
CREATE TABLE IF NOT EXISTS holiday (
    id SERIAL PRIMARY KEY,
    date DATE NOT NULL,
    name TEXT NOT NULL,
    is_working_day INT NOT NULL DEFAULT 1
);
");
$pdo->exec("CREATE UNIQUE INDEX IF NOT EXISTS holiday_date_name_idx ON holiday(date, name);");

$insertSql = "
INSERT INTO holiday (date, name, is_working_day)
VALUES (:date, :name, :is_working_day)
ON CONFLICT (date) DO UPDATE
  SET name = EXCLUDED.name,
      is_working_day = EXCLUDED.is_working_day
;
";
$insertStmt = $pdo->prepare($insertSql);

$totalInserted = 0;

echo "Citam praznike iz $holidayFile" . PHP_EOL;

foreach ($holidays as $h) {
    $name = $h['name'] ?? null;
    $dateIso = $h['date'] ?? null;
    if (!$name || !$dateIso) continue;

    $isWorking = isset($h['is_working_day']) ? (int) $h['is_working_day'] : 1;

    try {
        $insertStmt->execute([
            ':date' => $dateIso,
            ':name' => $name,
            ':is_working_day' => $isWorking
        ]);
        $totalInserted++;
    } catch (PDOException $e) {
        echo "DB greska za $dateIso / $name: " . $e->getMessage() . PHP_EOL;
        continue;
    }
}

echo "Gotovo. Ubacio/azurirao $totalInserted redova." . PHP_EOL;
