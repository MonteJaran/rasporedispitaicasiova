<?php
session_start();
header('Content-Type: application/json; charset=utf-8');
require_once __DIR__ . '/../../config/dbconnection.php';

if (!isset($_SESSION['role']) || $_SESSION['role'] !== 'ADMIN') {
    http_response_code(403);
    echo json_encode(['success' => false, 'message' => 'Nemate dozvolu za ovu akciju.']);
    exit;
}

$raw = file_get_contents('php://input');
$data = json_decode($raw, true);

if (!is_array($data)) {
    http_response_code(400);
    echo json_encode(['success' => false, 'message' => 'Neispravan JSON format podataka.']);
    exit;
}

$category      = $data['category'] ?? '';        // 'CLASS' ili 'COLLOQUIUM'
$eventId       = (int)($data['event_id'] ?? 0);  // ID prevučenog termina u academic_event
$targetEventId = (int)($data['target_event_id'] ?? 0); // ID termina sa kojim se mijenja (0 ako je prazno polje)
$scheduleId    = (int)($data['schedule_id'] ?? 0);
$semester      = (int)($data['semester'] ?? 0);

$oldDay   = (int)($data['old_day'] ?? 0);
$oldStart = trim($data['old_start'] ?? '');
$oldEnd   = trim($data['old_end'] ?? '');
$oldDate  = trim($data['old_date'] ?? '');

$newDay   = (int)($data['new_day'] ?? 0);
$newStart = trim($data['new_start'] ?? '');
$newEnd   = trim($data['new_end'] ?? '');
$newDate  = trim($data['new_date'] ?? '');

if ($eventId <= 0 || $newDay <= 0 || $newStart === '' || $newEnd === '') {
    echo json_encode([
        'success' => false,
        'message' => 'Nedostaju obavezni podaci o terminu (event_id, dan ili vrijeme).'
    ]);
    exit;
}

try {
    // =========================================================================
    // TODO (KOLEGA - BACKEND LOGIKA):
    // Ovdje dodati:
    // 1. Validaciju (da li je sala slobodna, da li je profesor slobodan, da li je praznik, dnevni limit itd.)
    //    Ako nije validno, vratiti: echo json_encode(['success' => false, 'message' => 'Razlog konflikta...']); exit;
    // 2. UPDATE u tabeli `academic_event` za $eventId (novi day, starts_at, ends_at, eventualno room_id)
    //    Ako je $targetEventId > 0 (zamjena dva termina), ažurirati i $targetEventId na $oldDay, $oldStart, $oldEnd!
    // =========================================================================

    echo json_encode([
        'success' => true,
        'message' => 'Povezivanje uspješno! Podaci o pomjeranju su primljeni na server.',
        'received' => [
            'category'        => $category,
            'event_id'        => $eventId,
            'target_event_id' => $targetEventId,
            'schedule_id'     => $scheduleId,
            'semester'        => $semester,
            'from'            => ['day' => $oldDay, 'start' => $oldStart, 'end' => $oldEnd, 'date' => $oldDate],
            'to'              => ['day' => $newDay, 'start' => $newStart, 'end' => $newEnd, 'date' => $newDate]
        ]
    ], JSON_UNESCAPED_UNICODE);

} catch (Exception $e) {
    http_response_code(500);
    echo json_encode(['success' => false, 'message' => 'Greška na serveru: ' . $e->getMessage()]);
}