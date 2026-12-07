<?php

class OccupancyService {
    private $pdo;

    public function __construct($pdo) {
        $this->pdo = $pdo;
        $this->ensureTableExists();
    }

    private function ensureTableExists() {
        $sql = "
            CREATE TABLE IF NOT EXISTS room_occupancy (
                id BIGSERIAL PRIMARY KEY,
                room_id BIGINT NOT NULL,
                weekday SMALLINT NOT NULL,
                start_time TIME NOT NULL,
                end_time TIME NOT NULL,
                faculty_code VARCHAR(20) NOT NULL,
                source_type VARCHAR(20) DEFAULT 'MANUAL',
                academic_year_id BIGINT NOT NULL,
                is_active BOOLEAN DEFAULT TRUE,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                CONSTRAINT fk_occupancy_room FOREIGN KEY (room_id) REFERENCES room(id),
                CONSTRAINT fk_occupancy_year FOREIGN KEY (academic_year_id) REFERENCES academic_year(id)
            );
        ";
        $this->pdo->exec($sql);
    }

    public function getActiveYear() {
        $stmt = $this->pdo->query("SELECT id, year_label FROM academic_year WHERE is_active = TRUE LIMIT 1");
        return $stmt->fetch(PDO::FETCH_ASSOC);
    }

    public function getRooms() {
        $rooms = [];
        $stmt = $this->pdo->query("SELECT id, code FROM room WHERE is_active = TRUE ORDER BY code");
        while ($r = $stmt->fetch(PDO::FETCH_ASSOC)) {
            $rooms[] = $r;
        }
        return $rooms;
    }

    public function getOccupancy($yearId) {
        $occupancy = [];
        $stmt = $this->pdo->prepare("
            SELECT room_id, weekday, start_time, end_time, faculty_code, source_type 
            FROM room_occupancy 
            WHERE academic_year_id = ? AND is_active = TRUE
        ");
        $stmt->execute([$yearId]);
        
        while ($o = $stmt->fetch(PDO::FETCH_ASSOC)) {
            // Format key: room_id-weekday-start_time (HH:MM)
            $key = $o['room_id'] . '-' . $o['weekday'] . '-' . substr($o['start_time'], 0, 5);
            $occupancy[$key] = $o;
        }
        return $occupancy;
    }

    public function getOccupancyStats($yearId) {
        $slotsPerDay = 13; // 08:00 - 21:00
        $daysPerWeek = 5;  // Pon - Pet
        $totalSlotsPerRoom = $slotsPerDay * $daysPerWeek; // 65 sati sedmično po sali

        $stmtRooms = $this->pdo->query("
            SELECT id, code, capacity, is_computer_lab, faculty_code
            FROM room
            WHERE is_active = TRUE
            ORDER BY code
        ");
        $rooms = $stmtRooms->fetchAll(PDO::FETCH_ASSOC);

        $stmtOcc = $this->pdo->prepare("
            SELECT room_id, faculty_code, COUNT(*) AS cnt
            FROM room_occupancy
            WHERE academic_year_id = ? AND is_active = TRUE
            GROUP BY room_id, faculty_code
        ");
        $stmtOcc->execute([$yearId]);
        $occRows = $stmtOcc->fetchAll(PDO::FETCH_ASSOC);

        $roomCounts = [];
        $facultyCounts = [
            'FIT' => 0,
            'FEB' => 0,
            'MTS' => 0,
            'PF'  => 0,
            'FSJ' => 0,
            'FVU' => 0,
        ];
        $totalOccupied = 0;

        foreach ($occRows as $row) {
            $rid = (int)$row['room_id'];
            $fac = strtoupper(trim((string)$row['faculty_code']));
            $cnt = (int)$row['cnt'];

            if (!isset($roomCounts[$rid])) {
                $roomCounts[$rid] = ['total' => 0, 'by_faculty' => []];
            }
            $roomCounts[$rid]['total'] += $cnt;
            $roomCounts[$rid]['by_faculty'][$fac] = ($roomCounts[$rid]['by_faculty'][$fac] ?? 0) + $cnt;

            if (!isset($facultyCounts[$fac])) {
                $facultyCounts[$fac] = 0;
            }
            $facultyCounts[$fac] += $cnt;
            $totalOccupied += $cnt;
        }

        $totalRooms = count($rooms);
        $totalCapacitySlots = $totalRooms * $totalSlotsPerRoom;
        $overallPercent = $totalCapacitySlots > 0
            ? round(($totalOccupied / $totalCapacitySlots) * 100, 1)
            : 0.0;
        $freePercent = $totalCapacitySlots > 0
            ? round(max(0, 100 - $overallPercent), 1)
            : 0.0;

        $facultyStats = [];
        foreach ($facultyCounts as $fac => $cnt) {
            $facultyStats[$fac] = [
                'slots'   => $cnt,
                'percent' => $totalCapacitySlots > 0 ? round(($cnt / $totalCapacitySlots) * 100, 1) : 0.0,
            ];
        }

        $roomStats = [];
        foreach ($rooms as $r) {
            $rid = (int)$r['id'];
            $used = $roomCounts[$rid]['total'] ?? 0;
            $pct = $totalSlotsPerRoom > 0 ? round(($used / $totalSlotsPerRoom) * 100, 1) : 0.0;
            $roomStats[] = [
                'id'              => $rid,
                'code'            => $r['code'],
                'capacity'        => (int)$r['capacity'],
                'is_computer_lab' => (bool)$r['is_computer_lab'],
                'faculty_code'    => $r['faculty_code'],
                'used_slots'      => $used,
                'total_slots'     => $totalSlotsPerRoom,
                'percent'         => $pct,
                'free_percent'    => round(max(0, 100 - $pct), 1),
                'by_faculty'      => $roomCounts[$rid]['by_faculty'] ?? [],
            ];
        }

        return [
            'total_rooms'          => $totalRooms,
            'slots_per_room'       => $totalSlotsPerRoom,
            'total_capacity_slots' => $totalCapacitySlots,
            'total_occupied_slots' => $totalOccupied,
            'overall_percent'      => $overallPercent,
            'free_percent'         => $freePercent,
            'by_faculty'           => $facultyStats,
            'rooms'                => $roomStats,
        ];
    }

    public function saveOccupancy($yearId, $selections, $facultyCode) {
        try {
            $this->pdo->beginTransaction();
            
            foreach ($selections as $sel) {
                $roomId   = (int)$sel['room_id'];
                $weekday  = (int)$sel['weekday'];
                $start    = $sel['start']; // Check format HH:MM
                $end      = $sel['end'];

                // 1. Delete existing active slot
                // We match start_time to identify the exact slot. 
                // OR we should perhaps delete valid overlaps? 
                // For simplicity and matching current logic, we delete exact matches on start_time.
                $stmtDel = $this->pdo->prepare("
                    DELETE FROM room_occupancy 
                    WHERE room_id = ? 
                      AND weekday = ? 
                      AND start_time = ? 
                      AND academic_year_id = ?
                ");
                $stmtDel->execute([$roomId, $weekday, $start, $yearId]);

                // 2. Insert new if faculty_code is set
                if (!empty($facultyCode)) {
                    $stmtIns = $this->pdo->prepare("
                        INSERT INTO room_occupancy 
                        (room_id, weekday, start_time, end_time, faculty_code, source_type, academic_year_id, is_active)
                        VALUES (?, ?, ?, ?, ?, 'MANUAL', ?, TRUE)
                    ");
                    $stmtIns->execute([$roomId, $weekday, $start, $end, $facultyCode, $yearId]);
                }
            }

            $this->pdo->commit();
            return ['success' => true];
        } catch (Exception $e) {
            if ($this->pdo->inTransaction()) {
                $this->pdo->rollBack();
            }
            return ['success' => false, 'error' => $e->getMessage()];
        }
    }
}