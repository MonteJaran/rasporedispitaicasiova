<?php

session_start();
require_once __DIR__ . '/../../../config/dbconnection.php';

header('Content-Type: application/json; charset=utf-8');

try {
    $pdo->exec("ALTER TABLE professor_availability ADD COLUMN IF NOT EXISTS requires_computer_lab BOOLEAN DEFAULT FALSE");
    $pdo->exec("ALTER TABLE professor_availability ADD COLUMN IF NOT EXISTS preferred_room_id BIGINT REFERENCES room(id)");
    $pdo->exec("ALTER TABLE professor_availability ADD COLUMN IF NOT EXISTS course_id BIGINT REFERENCES course(id)");
} catch (PDOException $e) {
}

function dayNameToWeekdayNum($day) {
    static $map = [
        'ponedeljak' => 1, 'monday' => 1,
        'utorak' => 2, 'tuesday' => 2,
        'srijeda' => 3, 'sreda' => 3, 'wednesday' => 3,
        'cetvrtak' => 4, 'četvrtak' => 4, 'thursday' => 4,
        'petak' => 5, 'friday' => 5,
    ];
    $key = mb_strtolower(trim((string)$day));
    if (isset($map[$key])) return $map[$key];
    return is_numeric($day) ? (int)$day : 0;
}

if (!isset($_SESSION['professor_id'])) {
    echo json_encode(['error' => 'Not authenticated']);
    exit;
}

$professorId = (int)$_SESSION['professor_id'];

$inputJSON = file_get_contents('php://input');
$inputData = json_decode($inputJSON, true);

$action = $_GET['action'] ?? $inputData['action'] ?? null;

if (!$action) {
    echo json_encode(['error' => 'Missing action']);
    exit;
}

switch ($action) {

    case 'get_professor_schedule':

        try {
            $scheduleStmt = $pdo->prepare("
            SELECT DISTINCT schedule_id
            FROM academic_event
            WHERE schedule_id IS NOT NULL AND locked_by_admin = TRUE
            ORDER BY schedule_id DESC
            LIMIT 1
        ");
            $scheduleStmt->execute();
            $scheduleIds = $scheduleStmt->fetchAll(PDO::FETCH_COLUMN);

            if (!$scheduleIds) {
                $scheduleStmt = $pdo->prepare("
                SELECT DISTINCT schedule_id
                FROM academic_event
                WHERE schedule_id IS NOT NULL
                ORDER BY schedule_id DESC
                LIMIT 1
            ");
                $scheduleStmt->execute();
                $scheduleIds = $scheduleStmt->fetchAll(PDO::FETCH_COLUMN);
            }

            if (!$scheduleIds) {
                echo json_encode([
                    'schedules' => [],
                    'schedule_ids' => []
                ]);
                break;
            }

            $in = implode(',', array_fill(0, count($scheduleIds), '?'));

            $stmt = $pdo->prepare("
            SELECT
                ae.id AS event_id,
                ae.status_enum,
                ae.schedule_id,
                ae.day,
                ae.starts_at,
                ae.ends_at,
                c.name AS coursename,
                r.code AS roomcode,
                c.semester,
                ae.type_enum,
                COALESCE(string_agg(DISTINCT p.full_name, ', ') FILTER (WHERE cp.role IN ('LECTURE', 'BOTH') OR (cp.role IS NULL AND cp.is_assistant = FALSE)), '') AS professors,
                COALESCE(string_agg(DISTINCT p.full_name, ', ') FILTER (WHERE cp.role IN ('EXERCISE', 'BOTH') OR (cp.role IS NULL AND cp.is_assistant = TRUE)), '') AS assistants
            FROM academic_event ae
            JOIN course c ON ae.course_id = c.id
            LEFT JOIN room r ON ae.room_id = r.id
            LEFT JOIN course_professor cp ON cp.course_id = c.id
            LEFT JOIN professor p ON p.id = cp.professor_id
            WHERE (ae.created_by_professor = ?
               OR EXISTS (
                   SELECT 1 FROM event_professor ep
                   WHERE ep.event_id = ae.id
                   AND ep.professor_id = ?
               ))
              AND ae.type_enum IN ('LECTURE','EXERCISE','LAB')
              AND ae.schedule_id IN ($in)
            GROUP BY ae.id, ae.status_enum, ae.schedule_id, ae.day, ae.starts_at, ae.ends_at, c.name, r.code, c.semester, ae.type_enum
            ORDER BY ae.schedule_id, c.semester, ae.day, ae.starts_at
        ");

            $params = array_merge([$professorId, $professorId], $scheduleIds);
            $stmt->execute($params);
            $rows = $stmt->fetchAll(PDO::FETCH_ASSOC);

            $data = [
                'schedules' => [],
                'schedule_ids' => $scheduleIds
            ];

            foreach ($scheduleIds as $sid) {
                $data['schedules'][$sid] = [];
            }

            $typeLabels = ['LECTURE' => 'Predavanje', 'EXERCISE' => 'Vježbe', 'LAB' => 'Lab'];

            foreach ($rows as $row) {
                $sid = (int)$row['schedule_id'];
                $sem = (int)$row['semester'];

                if (!isset($data['schedules'][$sid][$sem])) {
                    $data['schedules'][$sid][$sem] = [];
                }

                $lecturerName = $row['type_enum'] === 'EXERCISE' || $row['type_enum'] === 'LAB'
                    ? ($row['assistants'] !== '' ? $row['assistants'] : $row['professors'])
                    : ($row['professors'] !== '' ? $row['professors'] : $row['assistants']);

                $data['schedules'][$sid][$sem][] = [
                    'id' => (int)$row['event_id'],
                    'status' => $row['status_enum'] ?? 'SCHEDULED',
                    'day' => dayNameToWeekdayNum($row['day']),
                    'start' => substr($row['starts_at'], 11, 5),
                    'end' => substr($row['ends_at'], 11, 5),
                    'course' => $row['coursename'],
                    'room' => $row['roomcode'],
                    'type' => $row['type_enum'],
                    'type_label' => $typeLabels[$row['type_enum']] ?? $row['type_enum'],
                    'professor' => $lecturerName
                ];
            }

            echo json_encode($data, JSON_UNESCAPED_UNICODE);

        } catch (PDOException $e) {
            echo json_encode(['error' => $e->getMessage()]);
        }

        break;

    case 'get_holidays':

        try {
            $stmt = $pdo->query("SELECT date, name, is_working_day FROM holiday");
            $holidays = $stmt->fetchAll(PDO::FETCH_ASSOC);
            foreach ($holidays as &$h) {
                $h['is_working_day'] = (int)$h['is_working_day'] === 1;
            }
            unset($h);
            echo json_encode($holidays);
        } catch (PDOException $e) {
            echo json_encode([]);
        }

        break;

    case 'save_note':

        $date = $inputData['date'] ?? null;
        $content = trim($inputData['content'] ?? '');

        if (!$date || $content === '') {
            echo json_encode(['success' => false]);
            break;
        }

        $stmt = $pdo->prepare("
        INSERT INTO notes (professor_id, note_date, content)
        VALUES (?, ?, ?)
    ");
        $stmt->execute([$professorId, $date, $content]);

        echo json_encode([
            'success' => true,
            'id' => $pdo->lastInsertId()
        ]);

        break;

    case 'update_note':

        $id = $inputData['id'] ?? null;
        $content = trim($inputData['content'] ?? '');

        if (!$id || $content === '') {
            echo json_encode(['success' => false]);
            break;
        }

        $stmt = $pdo->prepare("
        UPDATE notes
        SET content = ?
        WHERE id = ? AND professor_id = ?
    ");
        $stmt->execute([$content, $id, $professorId]);

        echo json_encode(['success' => true]);

        break;

    case 'get_notes':

        $stmt = $pdo->prepare("
        SELECT id, note_date, content
        FROM notes
        WHERE professor_id = ?
    ");
        $stmt->execute([$professorId]);

        echo json_encode($stmt->fetchAll(PDO::FETCH_ASSOC));

        break;

    case 'delete_note':

        $id = $inputData['id'] ?? null;

        if (!$id) {
            echo json_encode(['success' => false]);
            break;
        }

        $stmt = $pdo->prepare("
        DELETE FROM notes
        WHERE id = ? AND professor_id = ?
    ");
        $stmt->execute([$id, $professorId]);

        echo json_encode(['success' => true]);

        break;

    case 'get_professor_events_summary':

        try {
            $stmt = $pdo->prepare("
            SELECT 
                ae.date::date AS event_date,
                SUM(CASE WHEN ae.type_enum='EXAM' THEN 1 ELSE 0 END) AS exams,
                SUM(CASE WHEN ae.type_enum='COLLOQUIUM' THEN 1 ELSE 0 END) AS colloquiums,
                COUNT(*) AS total
            FROM academic_event ae
            WHERE (ae.created_by_professor = ?
               OR EXISTS (
                   SELECT 1 FROM event_professor ep
                   WHERE ep.event_id = ae.id
                   AND ep.professor_id = ?
               ))
              AND ae.type_enum IN ('EXAM','COLLOQUIUM')
            GROUP BY ae.date::date
        ");

            $stmt->execute([$professorId, $professorId]);
            echo json_encode($stmt->fetchAll(PDO::FETCH_ASSOC));

        } catch (PDOException $e) {
            echo json_encode([]);
        }

        break;

    case 'save_availability':

        $availability = $inputData['data'] ?? [];

        if (!is_array($availability) || count($availability) === 0) {
            echo json_encode(['success' => false]);
            break;
        }

        try {
            $pdo->beginTransaction();

            $pdo->prepare("
            DELETE FROM professor_availability
            WHERE professor_id = ?
        ")->execute([$professorId]);

            $stmt = $pdo->prepare("
            INSERT INTO professor_availability
            (professor_id, weekday, start_time, end_time, requires_computer_lab, preferred_room_id, course_id)
            VALUES (?, ?, ?, ?, ?, ?, ?)
        ");

            $count = 0;

            foreach ($availability as $slot) {
                $day = (int)$slot['day'];
                if ($day < 1 || $day > 5) continue;

                $requiresComputerLab = !empty($slot['requires_computer_lab']) ? true : false;
                $preferredRoomId = (isset($slot['preferred_room_id']) && (int)$slot['preferred_room_id'] > 0)
                    ? (int)$slot['preferred_room_id'] : null;
                $courseId = (isset($slot['course_id']) && (int)$slot['course_id'] > 0)
                    ? (int)$slot['course_id'] : null;

                $stmt->execute([
                    $professorId,
                    $day,
                    $slot['from'],
                    $slot['to'],
                    $requiresComputerLab,
                    $preferredRoomId,
                    $courseId
                ]);
                $count++;
            }

            $pdo->commit();
            echo json_encode(['success' => true, 'count' => $count]);

        } catch (PDOException $e) {
            $pdo->rollBack();
            echo json_encode(['success' => false]);
        }

        break;

    case 'save_colloquium_weeks':

        $rows = $inputData['data'] ?? [];

        if (!is_array($rows)) {
            echo json_encode(['success' => false]);
            break;
        }

        try {
            $pdo->beginTransaction();

            $stmt = $pdo->prepare("
            UPDATE course
            SET colloquium_1_week = ?, colloquium_2_week = ?, final_exam_week = ?
            WHERE id = ?
        ");

            $count = 0;

            foreach ($rows as $r) {
                $id = (int)$r['course_id'];
                if (!$id) continue;

                $c1 = $r['colloquium_1_week'] ?: null;
                $c2 = $r['colloquium_2_week'] ?: null;
                $examWeek = $r['final_exam_week'] ?: null;

                $stmt->execute([$c1, $c2, $examWeek, $id]);
                $count++;
            }

            $pdo->commit();
            echo json_encode(['success' => true, 'count' => $count]);

        } catch (PDOException $e) {
            $pdo->rollBack();
            echo json_encode(['success' => false]);
        }

        break;

    case 'cancel_event':
        $eventId = isset($inputData['event_id']) ? (int)$inputData['event_id'] : 0;
        $reason = trim((string)($inputData['reason'] ?? ''));

        if ($eventId <= 0) {
            echo json_encode(['success' => false, 'error' => 'Neispravan ID događaja.']);
            break;
        }

        try {
            $checkStmt = $pdo->prepare("
                SELECT ae.id
                FROM academic_event ae
                WHERE ae.id = ?
                  AND (
                      ae.created_by_professor = ?
                      OR EXISTS (
                          SELECT 1 FROM event_professor ep
                          WHERE ep.event_id = ae.id
                            AND ep.professor_id = ?
                      )
                  )
            ");
            $checkStmt->execute([$eventId, $professorId, $professorId]);
            if (!$checkStmt->fetchColumn()) {
                echo json_encode(['success' => false, 'error' => 'Nemate pravo nad ovim terminom.']);
                break;
            }

            $upd = $pdo->prepare("
                UPDATE academic_event
                SET status_enum = 'CANCELLED',
                    cancellation_reason = ?,
                    cancelled_at = NOW()
                WHERE id = ?
            ");
            $upd->execute([$reason !== '' ? $reason : null, $eventId]);

            echo json_encode(['success' => true]);
        } catch (PDOException $e) {
            echo json_encode(['success' => false, 'error' => $e->getMessage()]);
        }
        break;

    case 'add_makeup_event':
        $cancelledEventId = isset($inputData['cancelled_event_id']) ? (int)$inputData['cancelled_event_id'] : 0;
        $startsAt = trim((string)($inputData['starts_at'] ?? ''));
        $endsAt = trim((string)($inputData['ends_at'] ?? ''));
        $roomId = (isset($inputData['room_id']) && (int)$inputData['room_id'] > 0) ? (int)$inputData['room_id'] : null;
        $isOnline = !empty($inputData['is_online']);
        $notes = trim((string)($inputData['notes'] ?? ''));

        if ($cancelledEventId <= 0 || $startsAt === '' || $endsAt === '') {
            echo json_encode(['success' => false, 'error' => 'Nedostaju obavezni podaci za nadoknadu.']);
            break;
        }

        if (strtotime($startsAt) === false || strtotime($endsAt) === false || strtotime($startsAt) >= strtotime($endsAt)) {
            echo json_encode(['success' => false, 'error' => 'Početak nadoknade mora biti prije kraja.']);
            break;
        }

        try {
            $origStmt = $pdo->prepare("
                SELECT ae.id, ae.course_id, ae.type_enum, ae.schedule_id
                FROM academic_event ae
                WHERE ae.id = ?
                  AND ae.status_enum = 'CANCELLED'
                  AND (
                      ae.created_by_professor = ?
                      OR EXISTS (
                          SELECT 1 FROM event_professor ep
                          WHERE ep.event_id = ae.id
                            AND ep.professor_id = ?
                      )
                  )
            ");
            $origStmt->execute([$cancelledEventId, $professorId, $professorId]);
            $orig = $origStmt->fetch(PDO::FETCH_ASSOC);

            if (!$orig) {
                echo json_encode(['success' => false, 'error' => 'Otkazani termin nije pronađen.']);
                break;
            }

            $pdo->beginTransaction();

            $ins = $pdo->prepare("
                INSERT INTO academic_event (
                    course_id, created_by_professor, type_enum,
                    starts_at, ends_at, date, room_id, is_online,
                    notes, is_published, locked_by_admin, schedule_id,
                    day, status_enum, makeup_for_event_id
                )
                VALUES (
                    ?, ?, ?,
                    ?, ?, (?)::date, ?, ?,
                    ?, TRUE, FALSE, ?,
                    TO_CHAR((?)::date, 'TMDay'), 'MAKEUP', ?
                )
                RETURNING id
            ");
            $ins->execute([
                $orig['course_id'],
                $professorId,
                $orig['type_enum'],
                $startsAt,
                $endsAt,
                $startsAt,
                $isOnline ? null : $roomId,
                $isOnline,
                $notes !== '' ? $notes : ('Nadoknada za termin #' . $cancelledEventId),
                $orig['schedule_id'],
                $startsAt,
                $cancelledEventId
            ]);
            $newId = $ins->fetchColumn();

            $epIns = $pdo->prepare("
                INSERT INTO event_professor (event_id, professor_id)
                VALUES (?, ?)
                ON CONFLICT DO NOTHING
            ");
            $epIns->execute([$newId, $professorId]);

            $pdo->commit();
            echo json_encode(['success' => true, 'id' => (int)$newId]);
        } catch (PDOException $e) {
            if ($pdo->inTransaction()) {
                $pdo->rollBack();
            }
            echo json_encode(['success' => false, 'error' => $e->getMessage()]);
        }
        break;

    case 'get_cancellations_summary':
        try {
            $stmt = $pdo->prepare("
                SELECT
                    ae.id,
                    ae.course_id,
                    c.name AS course_name,
                    c.semester,
                    ae.type_enum,
                    ae.starts_at,
                    ae.ends_at,
                    ae.date,
                    ae.cancellation_reason,
                    ae.cancelled_at,
                    COUNT(m.id) AS makeup_count,
                    COALESCE(
                        string_agg(
                            TO_CHAR(m.starts_at, 'DD.MM.YYYY HH24:MI') || '–' || TO_CHAR(m.ends_at, 'HH24:MI'),
                            ', ' ORDER BY m.starts_at
                        ),
                        ''
                    ) AS makeup_slots
                FROM academic_event ae
                LEFT JOIN course c ON c.id = ae.course_id
                LEFT JOIN academic_event m
                    ON m.makeup_for_event_id = ae.id
                   AND m.status_enum = 'MAKEUP'
                WHERE ae.status_enum = 'CANCELLED'
                  AND (
                      ae.created_by_professor = ?
                      OR EXISTS (
                          SELECT 1 FROM event_professor ep
                          WHERE ep.event_id = ae.id
                            AND ep.professor_id = ?
                      )
                  )
                GROUP BY ae.id, ae.course_id, c.name, c.semester, ae.type_enum,
                         ae.starts_at, ae.ends_at, ae.date, ae.cancellation_reason, ae.cancelled_at
                ORDER BY ae.starts_at DESC
            ");
            $stmt->execute([$professorId, $professorId]);
            $items = $stmt->fetchAll(PDO::FETCH_ASSOC);

            $cancelledCount = count($items);
            $compensatedCount = 0;
            foreach ($items as $item) {
                if ((int)$item['makeup_count'] > 0) {
                    $compensatedCount++;
                }
            }
            $remainingCount = max(0, $cancelledCount - $compensatedCount);

            echo json_encode([
                'success' => true,
                'summary' => [
                    'cancelled' => $cancelledCount,
                    'compensated' => $compensatedCount,
                    'remaining' => $remainingCount
                ],
                'items' => $items
            ], JSON_UNESCAPED_UNICODE);
        } catch (PDOException $e) {
            echo json_encode(['success' => false, 'error' => $e->getMessage()]);
        }
        break;

    default:
        echo json_encode(['error' => 'Unknown action']);

}