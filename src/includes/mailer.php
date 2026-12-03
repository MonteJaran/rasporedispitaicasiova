<?php
// Lokalna dostava poste: poruke se upisuju kao .eml fajlovi u MAIL_DIR umjesto slanja preko SMTP-a.

function mailer_env(string $key, string $default = ''): string
{
    static $env = null;

    if ($env === null) {
        $env = [];
        $path = dirname(__DIR__, 2) . '/.env';
        if (is_readable($path)) {
            $lines = file($path, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES);
            foreach ($lines as $line) {
                $line = trim($line);
                if ($line === '' || $line[0] === '#' || $line[0] === ';') {
                    continue;
                }
                $pos = strpos($line, '=');
                if ($pos === false) {
                    continue;
                }
                $k = trim(substr($line, 0, $pos));
                $v = trim(substr($line, $pos + 1));
                if (strlen($v) >= 2) {
                    $first = $v[0];
                    $last = $v[strlen($v) - 1];
                    if (($first === '"' && $last === '"') || ($first === "'" && $last === "'")) {
                        $v = substr($v, 1, -1);
                    }
                }
                $env[$k] = $v;
            }
        }
    }

    return (array_key_exists($key, $env) && $env[$key] !== '') ? $env[$key] : $default;
}

function mailer_dir(): string
{
    $root = dirname(__DIR__, 2);
    $dir = mailer_env('MAIL_DIR', 'storage/mail');

    // short English comment: treat the configured path as relative to the project root unless it is absolute
    if (!preg_match('~^([a-zA-Z]:[\\\\/]|[\\\\/])~', $dir)) {
        $dir = $root . '/' . $dir;
    }

    return rtrim(str_replace('\\', '/', $dir), '/');
}

function send_local_mail(
    string $emailAddress,
    string $subject,
    string $body,
    string $fromEmail = 'raspored@localhost',
    string $fromName = 'FIT Sistem'
): bool {
    $dir = mailer_dir();

    if (!is_dir($dir) && !@mkdir($dir, 0777, true) && !is_dir($dir)) {
        error_log('send_local_mail: ne mogu kreirati direktorijum ' . $dir);
        return false;
    }

    $now = new DateTimeImmutable('now');
    $safeTo = substr(preg_replace('/[^a-zA-Z0-9._-]/', '_', $emailAddress), 0, 48);
    $file = $dir . '/' . $now->format('Ymd-His') . '-' . $safeTo . '-' . bin2hex(random_bytes(3)) . '.eml';

    $message = 'Date: ' . $now->format(DATE_RFC2822) . "\r\n"
        . 'From: ' . $fromName . ' <' . $fromEmail . ">\r\n"
        . 'To: ' . $emailAddress . "\r\n"
        . 'Subject: ' . $subject . "\r\n"
        . "MIME-Version: 1.0\r\n"
        . "Content-Type: text/plain; charset=UTF-8\r\n"
        . "\r\n"
        . str_replace("\n", "\r\n", str_replace("\r\n", "\n", $body)) . "\r\n";

    if (file_put_contents($file, $message) === false) {
        error_log('send_local_mail: upis nije uspio u ' . $file);
        return false;
    }

    @file_put_contents(
        $dir . '/mailbox.log',
        $now->format('Y-m-d H:i:s') . '  ->  ' . $emailAddress . '  |  ' . $subject . '  |  ' . basename($file) . PHP_EOL,
        FILE_APPEND
    );

    return true;
}
