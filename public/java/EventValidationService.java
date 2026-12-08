import java.sql.*;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

public class EventValidationService {
    private Connection conn;
    private Map<Integer, Course> courses;
    private Map<Integer, Room> rooms;
    private Map<Integer, Professor> professors;
    private Map<Integer, AcademicEvent> academicEvents;
    private List<Holiday> holidays;
    private List<RoomOccupancySlot> roomOccupancy;
    private LocalDate winterStart;
    private LocalDate summerStart;
    private int activeAcademicYearId;

    private Map<String, List<Integer>> courseProfessorsByCourseAndRole;
    private Map<Integer, List<int[]>> availabilityByProfessor;
    private boolean staticLookupsLoaded = false;

    private int currentScheduleIndex = 0;
    private int currentCourseCounter = 0;

    private Map<Integer, List<AcademicEvent>> eventsByScheduleIdThisRun = new HashMap<>();

    public EventValidationService(Connection connection) {
        this.conn = connection;
        this.courses = new HashMap<>();
        this.rooms = new HashMap<>();
        this.professors = new HashMap<>();
        this.academicEvents = new HashMap<>();
        this.holidays = new ArrayList<>();
        this.roomOccupancy = new ArrayList<>();
        this.courseProfessorsByCourseAndRole = new HashMap<>();
        this.availabilityByProfessor = new HashMap<>();
        loadDataFromDatabase();
    }

    private void preloadStaticLookups() throws SQLException {
        if (staticLookupsLoaded) {
            return;
        }

        String cpQuery = "SELECT course_id, professor_id, is_assistant, role FROM course_professor ORDER BY id";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(cpQuery)) {
            while (rs.next()) {
                int cId = rs.getInt("course_id");
                int pId = rs.getInt("professor_id");
                String role = rs.getString("role");
                boolean isAsst = rs.getBoolean("is_assistant");

                boolean teachesLecture = "LECTURE".equalsIgnoreCase(role) || "BOTH".equalsIgnoreCase(role)
                        || (role == null && !isAsst);
                boolean teachesExercise = "EXERCISE".equalsIgnoreCase(role) || "BOTH".equalsIgnoreCase(role)
                        || (role == null && isAsst);

                if (teachesLecture) {
                    List<Integer> list = courseProfessorsByCourseAndRole
                            .computeIfAbsent(cId + "_false", k -> new ArrayList<>());
                    if (!list.contains(pId)) {
                        list.add(pId);
                    }
                }
                if (teachesExercise) {
                    List<Integer> list = courseProfessorsByCourseAndRole
                            .computeIfAbsent(cId + "_true", k -> new ArrayList<>());
                    if (!list.contains(pId)) {
                        list.add(pId);
                    }
                }
            }
        }

        String availQuery = "SELECT professor_id, course_id, weekday FROM professor_availability";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(availQuery)) {
            while (rs.next()) {
                int profId = rs.getInt("professor_id");
                int courseId = rs.getInt("course_id");
                if (rs.wasNull()) {
                    courseId = -1;
                }
                int weekday = rs.getInt("weekday");
                availabilityByProfessor
                        .computeIfAbsent(profId, k -> new ArrayList<>())
                        .add(new int[] { courseId, weekday });
            }
        }

        staticLookupsLoaded = true;
        System.out.println("Preloaded static lookups: " + courseProfessorsByCourseAndRole.size()
                + " course/role grupa, " + availabilityByProfessor.size() + " profesora sa dostupnošću");
    }

    private void loadDataFromDatabase() {
        try {
            loadAcademicYear();
            loadCourses();
            loadRooms();
            loadProfessors();
            loadAcademicEvents();
            loadHolidays();
        } catch (SQLException e) {
            System.err.println("Error loading data: " + e.getMessage());
        }

        loadRoomOccupancy();
    }

    private void loadAcademicYear() throws SQLException {
        String query = "SELECT id, winter_semester_start, summer_semester_start FROM academic_year WHERE is_active = TRUE LIMIT 1";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            if (rs.next()) {
                this.activeAcademicYearId = rs.getInt("id");
                java.sql.Date wStart = rs.getDate("winter_semester_start");
                java.sql.Date sStart = rs.getDate("summer_semester_start");
                if (wStart != null) this.winterStart = wStart.toLocalDate();
                if (sStart != null) this.summerStart = sStart.toLocalDate();
                System.out.println("Loaded academic year: Winter=" + this.winterStart + ", Summer=" + this.summerStart);
            } else {
                System.out.println("WARNING: No active academic year found. Colloquium dates cannot be calculated.");
            }
        }
    }

    private static final String OWN_FACULTY_CODE = "FIT";

    private void loadRoomOccupancy() {
        if (activeAcademicYearId <= 0) {
            return;
        }
        String query = "SELECT room_id, weekday, start_time, end_time FROM room_occupancy " +
                "WHERE academic_year_id = ? AND is_active = TRUE " +
                "AND (faculty_code IS NULL OR UPPER(faculty_code) != UPPER(?))";
        try (PreparedStatement ps = conn.prepareStatement(query)) {
            ps.setInt(1, activeAcademicYearId);
            ps.setString(2, OWN_FACULTY_CODE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String dayName = weekdayIntToName(rs.getInt("weekday"));
                    if (dayName == null) continue;
                    RoomOccupancySlot slot = new RoomOccupancySlot();
                    slot.roomId = rs.getInt("room_id");
                    slot.day = dayName;
                    slot.start = rs.getTime("start_time").toLocalTime();
                    slot.end = rs.getTime("end_time").toLocalTime();
                    roomOccupancy.add(slot);
                }
            }
            System.out.println("Loaded room occupancy slots: " + roomOccupancy.size());
        } catch (SQLException e) {
            System.out.println("Napomena: zauzetost sala nije učitana (" + e.getMessage() + ") - nastavlja se bez te provjere.");
        }
    }

    private boolean isRoomOccupiedExternally(int roomId, String day, LocalTime start, LocalTime end) {
        for (RoomOccupancySlot slot : roomOccupancy) {
            if (slot.roomId != roomId) continue;
            if (day == null || !day.equals(slot.day)) continue;
            if (start.isBefore(slot.end) && end.isAfter(slot.start)) {
                return true;
            }
        }
        return false;
    }

    private void loadCourses() throws SQLException {
        String query = "SELECT id, name, semester, code, " +
                "COALESCE(lectures_per_week, 2) as lectures_per_week, " +
                "COALESCE(exercises_per_week, 2) as exercises_per_week, " +
                "COALESCE(labs_per_week, 0) as labs_per_week, " +
                "COALESCE(is_online, FALSE) as is_online, " +
                "COALESCE(requires_computer_lab, FALSE) as requires_computer_lab, " +
                "expected_students, " +
                "COALESCE(parallel_groups, 1) as parallel_groups, " +
                "colloquium_1_week, colloquium_2_week " +
                "FROM course";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            int count = 0;
            while (rs.next()) {
                Course course = new Course();
                course.idCourse = rs.getInt("id");
                course.name = rs.getString("name");
                course.semester = rs.getInt("semester");
                course.code = rs.getString("code");
                course.lecturesPerWeek = rs.getInt("lectures_per_week");
                course.exercisesPerWeek = rs.getInt("exercises_per_week");
                course.labsPerWeek = rs.getInt("labs_per_week");
                course.isOnline = rs.getBoolean("is_online");
                course.requiresComputerLab = rs.getBoolean("requires_computer_lab");
                int expStudents = rs.getInt("expected_students");
                course.expectedStudents = rs.wasNull() ? null : expStudents;
                int parGroups = rs.getInt("parallel_groups");
                course.parallelGroups = parGroups > 0 ? parGroups : 1;

                int col1 = rs.getInt("colloquium_1_week");
                if (!rs.wasNull() && col1 > 0) {
                    course.colloquium1Week = col1;
                } else {
                    course.colloquium1Week = 4;
                    System.out.println("ℹ️  " + course.name + " - auto-configured to week 5");
                }

                int col2 = rs.getInt("colloquium_2_week");
                if (!rs.wasNull()) course.colloquium2Week = col2;
                else System.out.println("This course does not have set colloquium week 2!");

                if (!rs.wasNull() && col2 > 0) {
                    course.colloquium2Week = col2;
                } else {
                    course.colloquium2Week = 7;
                    System.out.println("ℹ️  " + course.name + " - auto-configured to week 5");
                }

                courses.put(course.idCourse, course);
                count++;
            }
            System.out.println("Loaded courses: " + count + " (with P+V+L workload and Colloquium weeks)");
        }
    }

    private void loadRooms() throws SQLException {
        String query = "SELECT id, code, capacity, is_computer_lab, is_active FROM room";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            int count = 0;
            while (rs.next()) {
                Room room = new Room();
                room.idRoom = rs.getInt("id");
                room.code = rs.getString("code");
                room.capacity = rs.getInt("capacity");
                room.isComputerLab = rs.getBoolean("is_computer_lab");
                room.isActive = rs.getBoolean("is_active");
                rooms.put(room.idRoom, room);
                count++;
            }
            System.out.println("Loaded rooms: " + count);
        }
    }

    private void loadProfessors() throws SQLException {
        String query = "SELECT id, full_name, email, is_active FROM professor";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            int count = 0;
            while (rs.next()) {
                Professor professor = new Professor();
                professor.idProfessor = rs.getInt("id");
                professor.fullName = rs.getString("full_name");
                professor.email = rs.getString("email");
                professor.isActive = rs.getBoolean("is_active");
                professors.put(professor.idProfessor, professor);
                count++;
            }
            System.out.println("Loaded professors: " + count);
        }
    }

    private void loadAcademicEvents() throws SQLException {
        String query = "SELECT id, course_id, created_by_professor, type_enum, starts_at, ends_at, " +
                "room_id, notes, is_published, locked_by_admin, schedule_id, day FROM academic_event";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            int count = 0;
            while (rs.next()) {
                AcademicEvent event = new AcademicEvent();
                event.idAcademicEvent = rs.getInt("id");
                event.idCourse = rs.getInt("course_id");
                event.idProfessor = (int) rs.getLong("created_by_professor");
                event.typeEnum = rs.getString("type_enum");
                event.day = rs.getString("day");
                event.notes = rs.getString("notes");
                event.isPublished = rs.getBoolean("is_published");
                event.lockedByAdmin = rs.getBoolean("locked_by_admin");
                event.scheduleId = rs.getInt("schedule_id");
                event.idRoom = rs.getInt("room_id");

                Timestamp startTs = rs.getTimestamp("starts_at");
                Timestamp endTs = rs.getTimestamp("ends_at");

                if (startTs != null) {
                    LocalDateTime startLdt = startTs.toLocalDateTime();
                    event.startsAt = startLdt;
                    event.date = startLdt.toLocalDate();
                    event.startTime = startLdt.toLocalTime();
                }
                if (endTs != null) {
                    LocalDateTime endLdt = endTs.toLocalDateTime();
                    event.endsAt = endLdt;
                    event.endTime = endLdt.toLocalTime();
                }

                academicEvents.put(event.idAcademicEvent, event);
                count++;
            }
            System.out.println("Loaded academic events: " + count);
        }
    }

    private void loadHolidays() throws SQLException {
        String query = "SELECT id, name, date FROM holiday";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            int count = 0;
            while (rs.next()) {
                Holiday holiday = new Holiday();
                holiday.idHoliday = rs.getInt("id");
                holiday.name = rs.getString("name");
                holiday.date = rs.getDate("date").toLocalDate();
                holidays.add(holiday);
                count++;
            }
            System.out.println("Loaded holidays: " + count);
        }
    }

    public static void main(String[] args) {
        Connection conn = null;
        try {
            EnvLoader env = EnvLoader.load();
            String host = env.get("DB_HOST");
            String port = env.get("DB_PORT");
            String name = env.get("DB_NAME");
            String user = env.get("DB_USER");
            String pass = env.get("DB_PASS");

            Class.forName("org.postgresql.Driver");
            conn = DriverManager.getConnection("jdbc:postgresql://" + host + ":" + port + "/" + name + "", user, pass);

            EventValidationService service = new EventValidationService(conn);

            if (args.length == 0) {
                System.out.println("Usage:");
                System.out.println("  java EventValidationService generateSchedule");
                System.out.println("  java EventValidationService generateExams winter");
                System.out.println("  java EventValidationService generateExams summer");
                return;
            }

            String command = args[0];

            if (command.equalsIgnoreCase("generateSchedule")) {
                String result = service.generateCompleteSchedule();
                System.out.println(result);
            }
            else if (command.equalsIgnoreCase("generateExams")) {
                if (args.length < 2) {
                    System.out.println("Usage: java EventValidationService generateExams [winter|summer]");
                    return;
                }
                int period = args[1].equalsIgnoreCase("winter") ? 1 : 2;
                ScheduleResult result = service.generateExamScheduleForPeriod(2026, period);
                System.out.println(result.message);
                System.out.println("Successful: " + result.successfulCourses);
                System.out.println("Failed: " + result.failedCourses);
            }
            else {
                System.out.println("Unknown command: " + command);
            }

        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            e.printStackTrace();
        } finally {
            if (conn != null) {
                try { conn.close(); } catch (SQLException e) { e.printStackTrace(); }
            }
        }
    }

    private void saveToAcademicEvent(int scheduleId, int courseId, int professorId, String day,
            LocalDateTime startsAt, LocalDateTime endsAt, int roomId, String typeEnum) throws SQLException {
        String insert = "INSERT INTO academic_event " +
                "(course_id, created_by_professor, type_enum, starts_at, ends_at, " +
                "room_id, notes, is_published, locked_by_admin, schedule_id, day) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id";
        int eventId = 0;
        try (PreparedStatement pstmt = conn.prepareStatement(insert)) {
            pstmt.setInt(1, courseId);
            pstmt.setLong(2, professorId);
            pstmt.setString(3, typeEnum);
            pstmt.setTimestamp(4, Timestamp.valueOf(startsAt));
            pstmt.setTimestamp(5, Timestamp.valueOf(endsAt));

            if (roomId > 0) {
                pstmt.setInt(6, roomId);
            } else {
                pstmt.setNull(6, java.sql.Types.BIGINT);
            }
            pstmt.setNull(7, java.sql.Types.VARCHAR);
            pstmt.setBoolean(8, true);
            pstmt.setBoolean(9, false);
            pstmt.setInt(10, scheduleId);
            pstmt.setString(11, day);
            try (ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    eventId = rs.getInt(1);
                }
            }
        }

        if (eventId > 0) {
            boolean isAssistantRole = "EXERCISE".equals(typeEnum) || "LAB".equals(typeEnum);
            linkAllCourseProfessorsToEvent(eventId, courseId, professorId, isAssistantRole);
        }
    }

    private void linkAllCourseProfessorsToEvent(int eventId, int courseId, int primaryProfessorId,
            boolean isAssistantRole) throws SQLException {
        List<Integer> cached = courseProfessorsByCourseAndRole.get(courseId + "_" + isAssistantRole);
        List<Integer> professorIds = new ArrayList<>(cached != null ? cached : Collections.emptyList());
        if (!professorIds.contains(primaryProfessorId)) {
            professorIds.add(primaryProfessorId);
        }

        String insertLink = "INSERT INTO event_professor (event_id, professor_id) VALUES (?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(insertLink)) {
            for (int pid : professorIds) {
                ps.setInt(1, eventId);
                ps.setInt(2, pid);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private LocalDateTime convertDayToDate(String day, LocalTime time) {
        LocalDate today = LocalDate.now();
        DayOfWeek targetDay = parseDayOfWeek(day);
        LocalDate targetDate = today.with(TemporalAdjusters.nextOrSame(targetDay));
        return LocalDateTime.of(targetDate, time);
    }

    private DayOfWeek parseDayOfWeek(String day) {
        switch (day.toLowerCase()) {
            case "ponedeljak":
            case "monday":
                return DayOfWeek.MONDAY;
            case "utorak":
            case "tuesday":
                return DayOfWeek.TUESDAY;
            case "srijeda":
            case "sreda":
            case "wednesday":
                return DayOfWeek.WEDNESDAY;
            case "cetvrtak":
            case "thursday":
                return DayOfWeek.THURSDAY;
            case "petak":
            case "friday":
                return DayOfWeek.FRIDAY;
            case "subota":
            case "saturday":
                return DayOfWeek.SATURDAY;
            case "nedelja":
            case "nedjelja":
            case "sunday":
                return DayOfWeek.SUNDAY;
            default:
                return DayOfWeek.MONDAY;
        }
    }

    private boolean hasConflict(String day, LocalDate date, int roomId, int professorId,
                            LocalTime startTime, LocalTime endTime) {
        return hasConflictInSchedule(day, date, roomId, professorId, startTime, endTime, -1);
    }

    private boolean hasConflictInSchedule(String day, LocalDate date, int roomId, int professorId,
                                        LocalTime startTime, LocalTime endTime, int scheduleId) {
        for (AcademicEvent event : academicEvents.values()) {

            if (scheduleId == -1 && event.scheduleId > 0) {
                continue;
            } else if (scheduleId > 0 && event.scheduleId != scheduleId) {
                continue;
            }

            boolean dayMatch = (day != null && event.day != null && event.day.equals(day));
            boolean dateMatch = (date != null && event.date != null && event.date.equals(date));

            if (dayMatch || dateMatch) {
                boolean roomMatch = (event.idRoom == roomId);
                boolean professorMatch = (event.idProfessor == professorId);

                if (roomMatch || professorMatch) {
                    if (startTime != null && endTime != null && event.startTime != null && event.endTime != null) {
                        if (startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime) &&
                            !startTime.equals(endTime)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private String addTeachingTerm(int courseId, int roomId, int professorId, String day,
            String startTimeStr, String endTimeStr, String typeEnum, String requiredRoomType) {
        try {
            Course course = courses.get(courseId);
            if (course == null) {
                return "ERROR: Course does not exist";
            }

            Room room = rooms.get(roomId);
            if (room == null) {
                return "ERROR: Room does not exist";
            }

            Professor professor = professors.get(professorId);
            if (professor == null) {
                return "ERROR: Professor does not exist";
            }

            if (!professor.isActive) {
                return "ERROR: Professor is not active";
            }

            LocalTime startTime = parseTime(startTimeStr);
            LocalTime endTime = parseTime(endTimeStr);

            if (room.capacity < 0) {
                return "ERROR: Room capacity is invalid";
            }

            if (!room.isActive) {
                return "ERROR: Room is not active";
            }

            if (hasConflict(day, null, roomId, professorId, startTime, endTime)) {
                for (AcademicEvent event : academicEvents.values()) {
                    if (event.day != null && event.day.equals(day)) {
                        if (startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime)) {
                            if (event.idRoom == roomId) {
                                return "ERROR: Room is occupied at that time";
                            }
                            if (event.idProfessor == professorId) {
                                return "ERROR: Professor is occupied at that time";
                            }
                        }
                    }
                }
            }

            String insert = "INSERT INTO academic_event (course_id, created_by_professor, type_enum, " +
                    "starts_at, ends_at, room_id, is_published, locked_by_admin, day) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement pstmt = conn.prepareStatement(insert)) {
                LocalDateTime startsAt = convertDayToDate(day, startTime);
                LocalDateTime endsAt = convertDayToDate(day, endTime);

                pstmt.setInt(1, courseId);
                pstmt.setLong(2, professorId);
                pstmt.setString(3, typeEnum);
                pstmt.setTimestamp(4, Timestamp.valueOf(startsAt));
                pstmt.setTimestamp(5, Timestamp.valueOf(endsAt));
                pstmt.setInt(6, roomId);
                pstmt.setBoolean(7, true);
                pstmt.setBoolean(8, false);
                pstmt.setString(9, day);
                pstmt.executeUpdate();

                AcademicEvent newEvent = new AcademicEvent();
                newEvent.idCourse = courseId;
                newEvent.idRoom = roomId;
                newEvent.idProfessor = professorId;
                newEvent.day = day;
                newEvent.startTime = startTime;
                newEvent.endTime = endTime;
                newEvent.typeEnum = typeEnum;
                newEvent.date = startsAt.toLocalDate();
                newEvent.startsAt = startsAt;
                newEvent.endsAt = endsAt;
                academicEvents.put(newEvent.idAcademicEvent, newEvent);
            }

            return "OK: " + typeEnum + " successfully added";
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    public String addLecture(int courseId, int roomId, int professorId, String day,
            String startTime, String endTime) {
        return addTeachingTerm(courseId, roomId, professorId, day, startTime, endTime, "LECTURE", "predavaliste");
    }

    public String addExercise(int courseId, int roomId, int professorId, String day,
            String startTime, String endTime) {
        return addTeachingTerm(courseId, roomId, professorId, day, startTime, endTime, "EXERCISE", "vjezbe");
    }

    public String addColloquium(int courseId, int roomId, int professorId, int supervisorProfessorId,
            String date, String startTimeStr, String endTimeStr) {
        try {
            Course course = courses.get(courseId);
            if (course == null) {
                return "ERROR: Course does not exist";
            }

            Room room = rooms.get(roomId);
            if (room == null) {
                return "ERROR: Room does not exist";
            }

            Professor professor = professors.get(professorId);
            if (professor == null) {
                return "ERROR: Professor does not exist";
            }

            Professor supervisor = professors.get(supervisorProfessorId);
            if (supervisor == null) {
                return "ERROR: Supervisor professor does not exist";
            }

            if (!professor.isActive || !supervisor.isActive) {
                return "ERROR: One or more professors are not active";
            }

            LocalDate colloquiumDate = LocalDate.parse(date);
            LocalTime startTime = parseTime(startTimeStr);
            LocalTime endTime = parseTime(endTimeStr);

            if (colloquiumDate.getDayOfWeek() == DayOfWeek.SUNDAY) {
                return "ERROR: Colloquium cannot be scheduled on Sunday";
            }

            for (Holiday holiday : holidays) {
                if (holiday.date.equals(colloquiumDate)) {
                    return "ERROR: Colloquium cannot be on holiday: " + holiday.name;
                }
            }

            LocalDate weekStart = colloquiumDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            LocalDate weekEnd = colloquiumDate.with(TemporalAdjusters.nextOrSame(DayOfWeek.FRIDAY));
            int colloquia = 0;
            for (AcademicEvent event : academicEvents.values()) {
                if ("COLLOQUIUM".equals(event.typeEnum) && event.date != null &&
                        !event.date.isBefore(weekStart) && !event.date.isAfter(weekEnd)) {
                    colloquia++;
                }
            }

            if (colloquia >= 2) {
                return "ERROR: Maximum 2 colloquia per week allowed";
            }

            if (room.capacity <= 0) {
                return "ERROR: Room capacity is invalid";
            }

            if (hasConflict(null, colloquiumDate, roomId, professorId, startTime, endTime)) {
                for (AcademicEvent event : academicEvents.values()) {
                    if (event.date != null && event.date.equals(colloquiumDate)) {
                        if (startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime)) {
                            if (event.idProfessor == professorId) {
                                return "ERROR: Professor is occupied at that time";
                            }
                            if (event.idRoom == roomId) {
                                return "ERROR: Room is occupied at that time";
                            }
                        }
                    }
                }
            }

            int supervisorCount = 0;
            for (AcademicEvent event : academicEvents.values()) {
                if ("COLLOQUIUM".equals(event.typeEnum) && event.idProfessor == supervisorProfessorId) {
                    supervisorCount++;
                }
            }

            if (supervisorCount >= 5) {
                return "WARNING: Supervisor already has " + supervisorCount + " colloquium supervisions";
            }

            String insert = "INSERT INTO academic_event (course_id, created_by_professor, type_enum, " +
                    "starts_at, ends_at, room_id, is_published, locked_by_admin) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement pstmt = conn.prepareStatement(insert)) {
                LocalDateTime startsAt = LocalDateTime.of(colloquiumDate, startTime);
                LocalDateTime endsAt = LocalDateTime.of(colloquiumDate, endTime);

                pstmt.setInt(1, courseId);
                pstmt.setLong(2, professorId);
                pstmt.setString(3, "COLLOQUIUM");
                pstmt.setTimestamp(4, Timestamp.valueOf(startsAt));
                pstmt.setTimestamp(5, Timestamp.valueOf(endsAt));
                pstmt.setInt(6, roomId);
                pstmt.setBoolean(7, true);
                pstmt.setBoolean(8, false);
                pstmt.executeUpdate();

                AcademicEvent newEvent = new AcademicEvent();
                newEvent.idCourse = courseId;
                newEvent.idRoom = roomId;
                newEvent.idProfessor = professorId;
                newEvent.typeEnum = "COLLOQUIUM";
                newEvent.date = colloquiumDate;
                newEvent.startTime = startTime;
                newEvent.endTime = endTime;
                newEvent.startsAt = LocalDateTime.of(colloquiumDate, startTime);
                newEvent.endsAt = LocalDateTime.of(colloquiumDate, endTime);
                academicEvents.put(newEvent.idAcademicEvent, newEvent);
            }

            return "OK: Colloquium successfully added";
        } catch (DateTimeParseException e) {
            return "ERROR: Invalid date format (YYYY-MM-DD) or time format (HH:mm:ss)";
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    public String addExam(int courseId, int roomId, int professorId, String date,
            String startTimeStr, String endTimeStr, String examType) {
        try {
            Course course = courses.get(courseId);
            if (course == null) {
                return "ERROR: Course does not exist";
            }

            Room room = rooms.get(roomId);
            if (room == null) {
                return "ERROR: Room does not exist";
            }

            Professor professor = professors.get(professorId);
            if (professor == null) {
                return "ERROR: Professor does not exist";
            }

            if (!professor.isActive) {
                return "ERROR: Professor is not active";
            }

            LocalDate examDate = LocalDate.parse(date);
            LocalTime startTime = parseTime(startTimeStr);
            LocalTime endTime = parseTime(endTimeStr);

            if (examDate.getDayOfWeek() == DayOfWeek.SUNDAY) {
                return "ERROR: Exam cannot be scheduled on Sunday";
            }

            for (Holiday holiday : holidays) {
                if (holiday.date.equals(examDate)) {
                    return "ERROR: Exam cannot be scheduled on holiday: " + holiday.name;
                }
            }

            if (room.capacity <= 0) {
                return "ERROR: Room capacity is invalid";
            }

            for (AcademicEvent event : academicEvents.values()) {
                if (event.idProfessor == professorId && event.date != null && event.date.equals(examDate)) {
                    if (event.typeEnum.contains("EXAM") || event.typeEnum.contains("COLLOQUIUM")) {
                        if (startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime)) {
                            return "ERROR: Professor is already assigned to another exam at that time";
                        }
                    }
                }

                if (event.idProfessor == professorId &&
                        (event.typeEnum.equals("LECTURE") || event.typeEnum.equals("EXERCISE"))) {
                    if (event.day != null && event.date == null) {
                        LocalDate nextOccurrence = examDate.with(
                                TemporalAdjusters.previousOrSame(DayOfWeek.valueOf(event.day.toUpperCase())));
                        if (nextOccurrence.equals(examDate) &&
                                startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime)) {
                            return "ERROR: Professor has " + event.typeEnum + " on " + event.day;
                        }
                    } else if (event.date != null && event.date.equals(examDate)) {
                        if (startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime)) {
                            return "ERROR: Professor has " + event.typeEnum + " at that time";
                        }
                    }
                }
            }

            if (hasConflict(null, examDate, roomId, professorId, startTime, endTime)) {
                for (AcademicEvent event : academicEvents.values()) {
                    if (event.date != null && event.date.equals(examDate)) {
                        if (startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime)) {
                            if (event.idRoom == roomId) {
                                return "ERROR: Room is occupied at that time";
                            }
                            if (event.idProfessor == professorId) {
                                return "ERROR: Professor is occupied at that time";
                            }
                        }
                    }
                }
            }

            String insert = "INSERT INTO academic_event (course_id, created_by_professor, type_enum, " +
                    "starts_at, ends_at, room_id, is_published, locked_by_admin) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement pstmt = conn.prepareStatement(insert)) {
                LocalDateTime startsAt = LocalDateTime.of(examDate, startTime);
                LocalDateTime endsAt = LocalDateTime.of(examDate, endTime);

                pstmt.setInt(1, courseId);
                pstmt.setLong(2, professorId);
                pstmt.setString(3, examType);
                pstmt.setTimestamp(4, Timestamp.valueOf(startsAt));
                pstmt.setTimestamp(5, Timestamp.valueOf(endsAt));
                pstmt.setInt(6, roomId);
                pstmt.setBoolean(7, true);
                pstmt.setBoolean(8, false);
                pstmt.executeUpdate();

                AcademicEvent newEvent = new AcademicEvent();
                newEvent.idCourse = courseId;
                newEvent.idRoom = roomId;
                newEvent.idProfessor = professorId;
                newEvent.typeEnum = examType;
                newEvent.date = examDate;
                newEvent.startTime = startTime;
                newEvent.endTime = endTime;
                newEvent.startsAt = LocalDateTime.of(examDate, startTime);
                newEvent.endsAt = LocalDateTime.of(examDate, endTime);
                academicEvents.put(newEvent.idAcademicEvent, newEvent);
            }

            return "OK: Exam successfully added";
        } catch (DateTimeParseException e) {
            return "ERROR: Invalid date format (YYYY-MM-DD) or time format (HH:mm:ss)";
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    public String checkCourseHours(int courseId) {
        Course course = courses.get(courseId);
        if (course == null) {
            return "ERROR: Course does not exist";
        }

        int lectureCount = 0;
        int exerciseCount = 0;

        for (AcademicEvent event : academicEvents.values()) {
            if (event.idCourse == courseId) {
                if ("LECTURE".equals(event.typeEnum)) {
                    lectureCount++;
                } else if ("EXERCISE".equals(event.typeEnum)) {
                    exerciseCount++;
                }
            }
        }

        StringBuilder info = new StringBuilder();
        info.append("COURSE: ").append(course.name).append("\n");
        info.append("CODE: ").append(course.code).append("\n");
        info.append("SEMESTER: ").append(course.semester).append("\n");
        info.append("--- EVENT COUNT ---\n");
        info.append("LECTURES: ").append(lectureCount).append("\n");
        info.append("EXERCISES: ").append(exerciseCount).append("\n");

        return info.toString();
    }

    public String generateCompleteSchedule() {
        try {
            System.out.println("=== STARTING AUTOMATIC COMPLETE SCHEDULE GENERATION ===\n");
            System.out.println("Using workload-based scheduling (P+V+L hours)\n");

            int scheduleId = generateNewScheduleId();
            System.out.println("Generated schedule_id: " + scheduleId + "\n");

            academicEvents = new HashMap<>();

            Map<Integer, Double> professorFlexibility = analyzeProfessorFlexibility();
            List<CoursePriority> priorities = determinePriorities(professorFlexibility);

            System.out.println("--- COURSE PRIORITIES (with workload) ---");
            for (CoursePriority cp : priorities) {
                Course c = cp.course;
                System.out.printf("Course: %-25s | P=%d V=%d L=%d (total=%d hrs) | Priority: %.2f\n",
                    c.name, c.lecturesPerWeek, c.exercisesPerWeek, c.labsPerWeek,
                    c.getTotalHoursPerWeek(), cp.priority);
            }

            int successfulCourses = 0;
            int partialCourses = 0;
            int failedCourses = 0;
            StringBuilder details = new StringBuilder();
            details.append("\n\n=== GENERATION DETAILS ===\n");

            for (CoursePriority cp : priorities) {
                Course course = cp.course;
                details.append("\n--- ").append(course.name)
                    .append(" (ID: ").append(course.idCourse)
                    .append(") P=").append(course.lecturesPerWeek)
                    .append(" V=").append(course.exercisesPerWeek)
                    .append(" L=").append(course.labsPerWeek)
                    .append(" ---\n");

                String result = generateCourseSchedule(course.idCourse, scheduleId);
                details.append(" [SCHEDULE] ").append(result).append("\n");

                if (result.startsWith("OK")) {
                    successfulCourses++;
                } else if (result.startsWith("WARNING")) {
                    partialCourses++;
                } else {
                    failedCourses++;
                }
            }

            System.out.println(details.toString());

            String summary = String.format(
                "\n=== SCHEDULE GENERATION COMPLETED ===\n" +
                "SCHEDULE_ID: %d\n" +
                "\nCOURSES:\n" +
                " ✓ Successful: %d\n" +
                " ⚠ Partial: %d\n" +
                " ✗ Failed: %d\n" +
                "\nTOTAL COURSES PROCESSED: %d\n" +
                "================================================",
                scheduleId, successfulCourses, partialCourses, failedCourses, priorities.size());

            System.out.println(summary);

            loadAcademicEvents();

            if (successfulCourses > 0) {

                String unlockAll = "UPDATE academic_event SET locked_by_admin = FALSE WHERE locked_by_admin = TRUE";
                try (PreparedStatement pstmt = conn.prepareStatement(unlockAll)) {
                    int unlocked = pstmt.executeUpdate();
                    System.out.println("✓ Unlocked " + unlocked + " old events from previous schedules");
                } catch (SQLException e) {
                    System.err.println("Warning: Could not unlock old schedules: " + e.getMessage());
                }

                String lockUpdate = "UPDATE academic_event SET locked_by_admin = TRUE WHERE schedule_id = ?";
                try (PreparedStatement pstmt = conn.prepareStatement(lockUpdate)) {
                    pstmt.setInt(1, scheduleId);
                    int lockedEvents = pstmt.executeUpdate();
                    System.out.println("✓ Schedule " + scheduleId + " automatically LOCKED! (" + lockedEvents + " events locked)");
                } catch (SQLException e) {
                    System.err.println("Warning: Could not lock schedule: " + e.getMessage());
                }
            }

            if (failedCourses > 0) {
                return "WARNING: Schedule partially generated (schedule_id: " + scheduleId +
                    "). Check details above.";
            }

            return "OK: Complete schedule successfully generated for all courses (schedule_id: " + scheduleId + ")!";

        } catch (Exception e) {
            e.printStackTrace();
            return "ERROR: " + e.getMessage();
        }
    }

    private int generateNewScheduleId() throws SQLException {

        String queryMaxId = "SELECT COALESCE(MAX(id), 0) + 1 as novi_id FROM schedule";
        int newId = 1;

        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(queryMaxId)) {
            if (rs.next()) {
                newId = rs.getInt("novi_id");
            }
        }

        String insertSchedule = "INSERT INTO schedule (id, name) VALUES (?, ?)";
        try (PreparedStatement pstmt = conn.prepareStatement(insertSchedule)) {
            pstmt.setInt(1, newId);
            pstmt.setString(2, "Auto-generated schedule " + newId + " - " +
                    java.time.LocalDateTime.now()
                            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            pstmt.executeUpdate();
        }

        return newId;
    }

    private String generateCourseSchedule(int courseId, int scheduleId) {
        try {
            Course course = courses.get(courseId);
            if (course == null)
                return "ERROR: Course does not exist";

            int totalHours = course.getTotalHoursPerWeek();
            if (totalHours < 4 || totalHours > 6) {
                return "WARNING: Course total hours should be 4-6, got " + totalHours + ". Skipping.";
            }

            int lectureProfessorId = findLectureProfessor(courseId);
            if (lectureProfessorId == 0) {
                return "ERROR: No professor assigned for lectures";
            }

            int exerciseProfessorId = findExerciseProfessor(courseId);
            if (exerciseProfessorId == 0) {
                exerciseProfessorId = lectureProfessorId;
            }

            List<String> availableDays = getPreferredDays(lectureProfessorId);
            if (availableDays.size() < 2) {

                List<String> defaultDays = Arrays.asList("ponedeljak", "utorak", "srijeda", "cetvrtak", "petak");
                for (String d : defaultDays) {
                    if (!availableDays.contains(d))
                        availableDays.add(d);
                }
            }

            List<Room> lectureRooms = getSuitableRooms(false, 30);
            List<Room> labRooms = getSuitableRooms(true, 20);

            if (lectureRooms.isEmpty()) {
                return "ERROR: No suitable rooms for lectures (need capacity >= 30)";
            }

            if (course.labsPerWeek > 0 && labRooms.isEmpty()) {
                labRooms = lectureRooms;
            }

            int addedTerms = 0;

            addedTerms = scheduleAsTwoDays(scheduleId, course,
                    lectureProfessorId, exerciseProfessorId,
                    availableDays, lectureRooms, labRooms);

            if (addedTerms == 0 && totalHours == 4) {
                addedTerms = scheduleAsOneBlock(scheduleId, course, lectureProfessorId,
                        availableDays, lectureRooms);
            }

            if (addedTerms > 0) {
                return "OK: Course '" + course.name + "' scheduled (" + totalHours +
                        " hours in " + (addedTerms == 1 ? "1 block" : "2 days") + ")";
            }

            return "ERROR: Could not find suitable time slots for " + course.name;

        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private int scheduleAsTwoDays(int scheduleId, Course course,
            int lectureProfId, int exerciseProfId,
            List<String> days, List<Room> lectureRooms, List<Room> labRooms) throws SQLException {

        String lectureDay = null;
        String exerciseDay = null;
        Room lectureRoom = null;
        Room exerciseRoom = null;
        LocalTime lectureStart = null;
        LocalTime exerciseStart = null;

        for (String day : days) {
            for (Room room : lectureRooms) {
                for (int hour = 8; hour <= 17 - course.lecturesPerWeek; hour++) {
                    LocalTime start = LocalTime.of(hour, 0);
                    LocalTime end = start.plusHours(course.lecturesPerWeek);

                    if (!hasConflictForBlock(day, room.idRoom, lectureProfId, start, end)) {
                        lectureDay = day;
                        lectureRoom = room;
                        lectureStart = start;
                        break;
                    }
                }
                if (lectureDay != null)
                    break;
            }
            if (lectureDay != null)
                break;
        }

        if (lectureDay == null)
            return 0;

        int exerciseHours = course.exercisesPerWeek + course.labsPerWeek;
        List<Room> exerciseRoomList = course.labsPerWeek > 0 ? labRooms : lectureRooms;

        for (String day : days) {
            if (day.equals(lectureDay))
                continue;

            for (Room room : exerciseRoomList) {
                for (int hour = 8; hour <= 17 - exerciseHours; hour++) {
                    LocalTime start = LocalTime.of(hour, 0);
                    LocalTime end = start.plusHours(exerciseHours);

                    if (!hasConflictForBlock(day, room.idRoom, exerciseProfId, start, end)) {
                        exerciseDay = day;
                        exerciseRoom = room;
                        exerciseStart = start;
                        break;
                    }
                }
                if (exerciseDay != null)
                    break;
            }
            if (exerciseDay != null)
                break;
        }

        if (exerciseDay == null)
            return 0;

        LocalTime currentTime = lectureStart;
        for (int i = 0; i < course.lecturesPerWeek; i++) {
            LocalDateTime startsAt = convertDayToDate(lectureDay, currentTime);
            LocalDateTime endsAt = startsAt.plusHours(1);
            saveToAcademicEvent(scheduleId, course.idCourse, lectureProfId,
                    lectureDay, startsAt, endsAt, lectureRoom.idRoom, "LECTURE");
            addEventToCache(course.idCourse, lectureRoom.idRoom, lectureProfId,
                    lectureDay, currentTime, currentTime.plusHours(1), "LECTURE", scheduleId);
            currentTime = currentTime.plusHours(1);
        }

        currentTime = exerciseStart;
        for (int i = 0; i < course.exercisesPerWeek; i++) {
            LocalDateTime startsAt = convertDayToDate(exerciseDay, currentTime);
            LocalDateTime endsAt = startsAt.plusHours(1);
            saveToAcademicEvent(scheduleId, course.idCourse, exerciseProfId,
                    exerciseDay, startsAt, endsAt, exerciseRoom.idRoom, "EXERCISE");
            addEventToCache(course.idCourse, exerciseRoom.idRoom, exerciseProfId,
                    exerciseDay, currentTime, currentTime.plusHours(1), "EXERCISE", scheduleId);
            currentTime = currentTime.plusHours(1);
        }

        for (int i = 0; i < course.labsPerWeek; i++) {
            LocalDateTime startsAt = convertDayToDate(exerciseDay, currentTime);
            LocalDateTime endsAt = startsAt.plusHours(1);
            saveToAcademicEvent(scheduleId, course.idCourse, exerciseProfId,
                    exerciseDay, startsAt, endsAt, exerciseRoom.idRoom, "LAB");
            addEventToCache(course.idCourse, exerciseRoom.idRoom, exerciseProfId,
                    exerciseDay, currentTime, currentTime.plusHours(1), "LAB", scheduleId);
            currentTime = currentTime.plusHours(1);
        }

        System.out.println("  -> Scheduled: " + course.name + " - " +
                course.lecturesPerWeek + "P on " + lectureDay + " @ " + lectureStart +
                ", " + (course.exercisesPerWeek + course.labsPerWeek) + "(V+L) on " +
                exerciseDay + " @ " + exerciseStart);

        return 2;
    }

    private int scheduleAsOneBlock(int scheduleId, Course course, int professorId,
            List<String> days, List<Room> rooms) throws SQLException {

        int totalHours = course.getTotalHoursPerWeek();

        for (String day : days) {
            for (Room room : rooms) {
                for (int hour = 8; hour <= 17 - totalHours; hour++) {
                    LocalTime startTime = LocalTime.of(hour, 0);
                    LocalTime endTime = startTime.plusHours(totalHours);

                    if (!hasConflictForBlock(day, room.idRoom, professorId, startTime, endTime)) {

                        LocalTime currentTime = startTime;

                        for (int i = 0; i < course.lecturesPerWeek; i++) {
                            LocalDateTime startsAt = convertDayToDate(day, currentTime);
                            LocalDateTime endsAt = startsAt.plusHours(1);
                            saveToAcademicEvent(scheduleId, course.idCourse, professorId,
                                    day, startsAt, endsAt, room.idRoom, "LECTURE");
                            addEventToCache(course.idCourse, room.idRoom, professorId,
                                    day, currentTime, currentTime.plusHours(1), "LECTURE", scheduleId);
                            currentTime = currentTime.plusHours(1);
                        }

                        for (int i = 0; i < course.exercisesPerWeek; i++) {
                            LocalDateTime startsAt = convertDayToDate(day, currentTime);
                            LocalDateTime endsAt = startsAt.plusHours(1);
                            saveToAcademicEvent(scheduleId, course.idCourse, professorId,
                                    day, startsAt, endsAt, room.idRoom, "EXERCISE");
                            addEventToCache(course.idCourse, room.idRoom, professorId,
                                    day, currentTime, currentTime.plusHours(1), "EXERCISE", scheduleId);
                            currentTime = currentTime.plusHours(1);
                        }

                        for (int i = 0; i < course.labsPerWeek; i++) {
                            LocalDateTime startsAt = convertDayToDate(day, currentTime);
                            LocalDateTime endsAt = startsAt.plusHours(1);
                            saveToAcademicEvent(scheduleId, course.idCourse, professorId,
                                    day, startsAt, endsAt, room.idRoom, "LAB");
                            addEventToCache(course.idCourse, room.idRoom, professorId,
                                    day, currentTime, currentTime.plusHours(1), "LAB", scheduleId);
                            currentTime = currentTime.plusHours(1);
                        }

                        System.out.println("  -> Scheduled: " + course.name + " - " +
                                totalHours + " hours in 1 block on " + day + " @ " + startTime);
                        return 1;
                    }
                }
            }
        }
        return 0;
    }

    private boolean hasConflictForBlock(String day, int roomId, int professorId,
            LocalTime startTime, LocalTime endTime) {

        LocalTime current = startTime;
        while (current.isBefore(endTime)) {
            if (hasConflict(day, null, roomId, professorId, current, current.plusHours(1))) {
                return true;
            }
            current = current.plusHours(1);
        }
        return false;
    }

    private void addEventToCache(int courseId, int roomId, int profId,
            String day, LocalTime start, LocalTime end, String type, int scheduleId) {
        AcademicEvent newEvent = new AcademicEvent();
        newEvent.idCourse = courseId;
        newEvent.idRoom = roomId;
        newEvent.idProfessor = profId;
        newEvent.day = day;
        newEvent.startTime = start;
        newEvent.endTime = end;
        newEvent.typeEnum = type;
        newEvent.scheduleId = scheduleId;
        newEvent.date = convertDayToDate(day, start).toLocalDate();
        academicEvents.put(newEvent.hashCode(), newEvent);
        eventsByScheduleIdThisRun.computeIfAbsent(scheduleId, k -> new ArrayList<>()).add(newEvent);
    }

    private List<String> getPreferredDays(int professorId) {
        List<String> days = new ArrayList<>();
        List<int[]> rows = availabilityByProfessor.get(professorId);
        if (rows != null) {
            for (int[] row : rows) {

                String dayName = weekdayIntToName(row[1]);
                if (dayName != null && !days.contains(dayName))
                    days.add(dayName);
            }
        }
        return days;
    }

    private List<String> getPreferredDaysForCourse(int professorId, int courseId) {
        List<String> days = new ArrayList<>();
        List<int[]> rows = availabilityByProfessor.get(professorId);
        if (rows != null) {
            for (int[] row : rows) {
                if (row[0] != courseId)
                    continue;
                String dayName = weekdayIntToName(row[1]);
                if (dayName != null && !days.contains(dayName))
                    days.add(dayName);
            }
        }
        if (!days.isEmpty()) {
            return days;
        }
        return getPreferredDays(professorId);
    }

    private String weekdayIntToName(int weekday) {
        switch (weekday) {
            case 1: return "ponedeljak";
            case 2: return "utorak";
            case 3: return "srijeda";
            case 4: return "cetvrtak";
            case 5: return "petak";
            default: return null;
        }
    }

    private List<Room> getSuitableRooms(boolean needsComputerLab, int minCapacity) {
        List<Room> result = new ArrayList<>();
        for (Room room : rooms.values()) {
            if (room.isActive && room.capacity >= minCapacity) {
                if (!needsComputerLab || room.isComputerLab) {
                    result.add(room);
                }
            }
        }
        return result;
    }

    private List<Room> orderRoomsByLoad(int scheduleId, List<Room> candidates) {
        if (candidates.size() < 2) {
            return candidates;
        }
        Map<Integer, Long> minutesByRoom = new HashMap<>();
        for (AcademicEvent event : eventsByScheduleIdThisRun.getOrDefault(scheduleId, Collections.emptyList())) {
            if (event.idRoom <= 0 || event.startTime == null || event.endTime == null) continue;
            minutesByRoom.merge(event.idRoom, Duration.between(event.startTime, event.endTime).toMinutes(), Long::sum);
        }
        List<Room> ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator
                .comparingLong((Room r) -> minutesByRoom.getOrDefault(r.idRoom, 0L))
                .thenComparingInt(r -> r.idRoom));
        return ordered;
    }

    private int findLectureProfessor(int courseId) throws SQLException {
        List<Integer> profs = courseProfessorsByCourseAndRole.get(courseId + "_false");
        return (profs != null && !profs.isEmpty()) ? profs.get(0) : 0;
    }

    private int findExerciseProfessor(int courseId) throws SQLException {
        List<Integer> profs = courseProfessorsByCourseAndRole.get(courseId + "_true");
        return (profs != null && !profs.isEmpty()) ? profs.get(0) : 0;
    }

    private Map<Integer, Double> analyzeProfessorFlexibility() {
        Map<Integer, Double> flexibility = new HashMap<>();

        for (Professor prof : professors.values()) {
            double score = 1.0;

            try {

                String queryPref = "SELECT COUNT(DISTINCT weekday) as broj_dana FROM professor_availability " +
                        "WHERE id = ?";
                try (PreparedStatement ps = conn.prepareStatement(queryPref)) {
                    ps.setInt(1, prof.idProfessor);
                    try (ResultSet rs = ps.executeQuery()) {
                        int preferredDays = 0;
                        if (rs.next()) {
                            preferredDays = rs.getInt("broj_dana");
                        }

                        if (preferredDays == 0) {
                            score *= 0.8;
                        } else if (preferredDays == 1) {
                            score *= 0.3;
                        } else if (preferredDays == 2) {
                            score *= 0.5;
                        } else if (preferredDays == 3) {
                            score *= 0.7;
                        } else {
                            score *= 1.0;
                        }
                    }
                }

                int busyTerms = 0;
                for (AcademicEvent event : academicEvents.values()) {
                    if (event.idProfessor == prof.idProfessor) {
                        busyTerms++;
                    }
                }

                if (busyTerms == 0) {
                    score *= 1.0;
                } else if (busyTerms <= 4) {
                    score *= 0.9;
                } else if (busyTerms <= 9) {
                    score *= 0.7;
                } else if (busyTerms <= 14) {
                    score *= 0.5;
                } else if (busyTerms <= 19) {
                    score *= 0.3;
                } else {
                    score *= 0.1;
                }
            } catch (SQLException e) {
                System.err.println("Error analyzing professor " + prof.idProfessor + ": " + e.getMessage());
                score = 0.5;
            }

            flexibility.put(prof.idProfessor, score);
        }

        return flexibility;
    }

   private List<CoursePriority> determinePriorities(Map<Integer, Double> professorFlexibility) {
        List<CoursePriority> priorities = new ArrayList<>();

        for (Course course : courses.values()) {
            try {
                CoursePriority cp = new CoursePriority();
                cp.course = course;

                String queryLec = "SELECT professor_id FROM course_professor WHERE course_id = ? " +
                        "AND (role IN ('LECTURE', 'BOTH') OR (role IS NULL AND is_assistant = false)) " +
                        "ORDER BY CASE role WHEN 'LECTURE' THEN 1 WHEN 'BOTH' THEN 2 ELSE 3 END, id LIMIT 1";
                try (PreparedStatement ps = conn.prepareStatement(queryLec)) {
                    ps.setInt(1, course.idCourse);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            int profId = rs.getInt("professor_id");
                            cp.primaryProfessor = professors.get(profId);
                            cp.primaryFlexibility = professorFlexibility.getOrDefault(profId, 0.5);
                        }
                    }
                }

                String queryEx = "SELECT professor_id FROM course_professor WHERE course_id = ? " +
                        "AND (role IN ('EXERCISE', 'BOTH') OR (role IS NULL AND is_assistant = true)) " +
                        "ORDER BY CASE role WHEN 'EXERCISE' THEN 1 WHEN 'BOTH' THEN 2 ELSE 3 END, id LIMIT 1";
                try (PreparedStatement ps = conn.prepareStatement(queryEx)) {
                    ps.setInt(1, course.idCourse);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            int profId = rs.getInt("professor_id");
                            cp.secondaryProfessor = professors.get(profId);
                            cp.secondaryFlexibility = professorFlexibility.getOrDefault(profId, 0.5);
                        }
                    }
                }

                double avgFlexibility = (cp.primaryFlexibility + cp.secondaryFlexibility) / 2.0;
                cp.priority = 1.0 - avgFlexibility;

                if (cp.primaryProfessor == null) {
                    cp.priority += 0.5;
                }
                if (cp.secondaryProfessor == null) {
                    cp.priority += 0.5;
                }

                if (cp.primaryProfessor != null || cp.secondaryProfessor != null) {
                    priorities.add(cp);
                }
            } catch (SQLException e) {
                System.err.println("Error determining priority for course " + course.idCourse + ": " +
                        e.getMessage());
            }
        }

        priorities.sort((a, b) -> Double.compare(b.priority, a.priority));
        return priorities;
    }

    public String generateLectureSchedule(int courseId) {
        return generateLectureSchedule(courseId, null);
    }

    private boolean isOnlineClass(Course course) {
        if (course == null)
            return false;
        return course.isOnline;
    }

    public String generateLectureSchedule(int courseId, Integer scheduleIdParam) {
        try {
            Course course = courses.get(courseId);
            if (course == null) {
                return "ERROR: Course does not exist";
            }

            int scheduleId = (scheduleIdParam != null) ? scheduleIdParam : generateNewScheduleId();

            String queryProf = "SELECT professor_id FROM course_professor WHERE course_id = ? " +
                    "AND (role IN ('LECTURE', 'BOTH') OR (role IS NULL AND is_assistant = false)) " +
                    "ORDER BY CASE role WHEN 'LECTURE' THEN 1 WHEN 'BOTH' THEN 2 ELSE 3 END, id LIMIT 1";
            int professorId = 0;
            try (PreparedStatement ps = conn.prepareStatement(queryProf)) {
                ps.setInt(1, courseId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        professorId = (int) rs.getLong("professor_id");
                    } else {
                        return "ERROR: No professor assigned for lectures";
                    }
                }
            }

            Professor professor = professors.get(professorId);
            if (professor == null || !professor.isActive) {
                return "ERROR: Professor not found or not active";
            }

            List<String> preferredDays = new ArrayList<>();
            Map<String, String> preferredTimes = new HashMap<>();

            String queryPref = "SELECT weekday, start_time FROM professor_availability WHERE id = ?";
            try (PreparedStatement ps = conn.prepareStatement(queryPref)) {
                ps.setInt(1, professorId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String day = rs.getString("weekday");
                        Time time = rs.getTime("start_time");
                        preferredDays.add(day);
                        preferredTimes.put(day, time != null ? time.toString() : "09:00:00");
                    }
                }
            }

            if (preferredDays.isEmpty()) {
                preferredDays.addAll(Arrays.asList("ponedeljak", "utorak", "srijeda"));
            }

            List<Room> suitableRooms = new ArrayList<>();
            for (Room room : rooms.values()) {

                if (room.isActive && room.capacity >= 30) {
                    suitableRooms.add(room);
                }
            }

            if (suitableRooms.isEmpty()) {
                return "ERROR: No suitable rooms for lectures";
            }

            int addedTerms = 0;
            for (String day : preferredDays) {
                for (Room room : suitableRooms) {
                    String timeStr = preferredTimes.getOrDefault(day, "09:00:00");
                    LocalTime startTime = parseTime(timeStr);
                    LocalTime endTime = startTime.plusHours(1);

                    if (!hasConflict(day, null, room.idRoom, professorId, startTime, endTime)) {
                        LocalDateTime startsAt = convertDayToDate(day, startTime);
                        LocalDateTime endsAt = convertDayToDate(day, endTime);

                        saveToAcademicEvent(scheduleId, courseId, professorId, day, startsAt, endsAt, room.idRoom,
                                "LECTURE");

                        AcademicEvent newEvent = new AcademicEvent();
                        newEvent.idCourse = courseId;
                        newEvent.idRoom = room.idRoom;
                        newEvent.idProfessor = professorId;
                        newEvent.day = day;
                        newEvent.startTime = startTime;
                        newEvent.endTime = endTime;
                        newEvent.typeEnum = "LECTURE";
                        newEvent.scheduleId = scheduleId;
                        academicEvents.put(newEvent.idAcademicEvent, newEvent);
                        addedTerms++;
                        break;
                    }
                }
            }

            return "OK: Lectures scheduled (" + addedTerms + " terms, schedule_id: " + scheduleId + ")";
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    public String generateExerciseSchedule(int courseId) {
        return generateExerciseSchedule(courseId, null);
    }

    public String generateExerciseSchedule(int courseId, Integer scheduleIdParam) {
        try {
            Course course = courses.get(courseId);
            if (course == null) {
                return "ERROR: Course does not exist";
            }

            int scheduleId = (scheduleIdParam != null) ? scheduleIdParam : generateNewScheduleId();

            String queryAssistant = "SELECT professor_id FROM course_professor WHERE course_id = ? " +
        "AND (role IN ('EXERCISE', 'BOTH') OR (role IS NULL AND is_assistant = true)) " +
        "ORDER BY CASE role WHEN 'EXERCISE' THEN 1 WHEN 'BOTH' THEN 2 ELSE 3 END, id LIMIT 1";
            int professorId = 0;
            boolean hasAssistant = false;

            try (PreparedStatement ps = conn.prepareStatement(queryAssistant)) {
                ps.setInt(1, courseId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        professorId = rs.getInt("professor_id");
                        hasAssistant = true;
                    }
                }
            }

            if (!hasAssistant) {
                String queryProfessor = "SELECT professor_id FROM course_professor WHERE course_id = ? " +
                        "AND (role IN ('LECTURE', 'BOTH') OR (role IS NULL AND is_assistant = false)) " +
                        "ORDER BY CASE role WHEN 'LECTURE' THEN 1 WHEN 'BOTH' THEN 2 ELSE 3 END, id LIMIT 1";
                try (PreparedStatement ps = conn.prepareStatement(queryProfessor)) {
                    ps.setInt(1, courseId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            professorId = rs.getInt("professor_id");
                        } else {
                            return "ERROR: No professor assigned for exercises";
                        }
                    }
                }
            }

            Professor professor = professors.get(professorId);
            if (professor == null || !professor.isActive) {
                return "ERROR: Professor not found or not active";
            }

            List<String> preferredDays = new ArrayList<>();
            Map<String, String> preferredTimes = new HashMap<>();

            String queryPref = "SELECT weekday, start_time FROM professor_availability WHERE id = ?";
            try (PreparedStatement ps = conn.prepareStatement(queryPref)) {
                ps.setInt(1, professorId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String day = rs.getString("weekday");
                        Time time = rs.getTime("start_time");
                        preferredDays.add(day);
                        preferredTimes.put(day, time != null ? time.toString() : "10:00:00");
                    }
                }
            }

            if (preferredDays.isEmpty()) {
                preferredDays.addAll(Arrays.asList("utorak", "cetvrtak"));
            }

            List<Room> suitableRooms = new ArrayList<>();
            for (Room room : rooms.values()) {

                if (room.isActive && room.capacity >= 20) {
                    suitableRooms.add(room);
                }
            }

            if (suitableRooms.isEmpty()) {
                return "ERROR: No suitable rooms for exercises";
            }

            int addedTerms = 0;
            for (String day : preferredDays) {
                for (Room room : suitableRooms) {
                    String timeStr = preferredTimes.getOrDefault(day, "10:00:00");
                    LocalTime startTime = parseTime(timeStr);
                    LocalTime endTime = startTime.plusHours(1);

                    if (!hasConflict(day, null, room.idRoom, professorId, startTime, endTime)) {
                        LocalDateTime startsAt = convertDayToDate(day, startTime);
                        LocalDateTime endsAt = convertDayToDate(day, endTime);

                        saveToAcademicEvent(scheduleId, courseId, professorId, day, startsAt, endsAt, room.idRoom,
                                "EXERCISE");

                        AcademicEvent newEvent = new AcademicEvent();
                        newEvent.idCourse = courseId;
                        newEvent.idRoom = room.idRoom;
                        newEvent.idProfessor = professorId;
                        newEvent.day = day;
                        newEvent.startTime = startTime;
                        newEvent.endTime = endTime;
                        newEvent.typeEnum = "EXERCISE";
                        newEvent.scheduleId = scheduleId;
                        academicEvents.put(newEvent.idAcademicEvent, newEvent);
                        addedTerms++;
                        break;
                    }
                }
            }

            return "OK: Exercises scheduled (" + addedTerms + " terms, schedule_id: " + scheduleId + ")";
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private LocalTime parseTime(String timeStr) throws IllegalArgumentException {
        try {
            return LocalTime.parse(timeStr);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid time format: " + timeStr +
                    ". Expected HH:mm:ss or HH:mm", e);
        }
    }

    public List<AcademicEvent> getEventsBySchedule(int scheduleIdFilter) throws SQLException {
        List<AcademicEvent> result = new ArrayList<>();
        String sql = "SELECT id, course_id, created_by_professor, type_enum, " +
                "starts_at, ends_at, room_id, notes, schedule_id " +
                "FROM academic_event WHERE schedule_id = ? ORDER BY starts_at";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, scheduleIdFilter);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    AcademicEvent event = new AcademicEvent();
                    event.idAcademicEvent = rs.getInt("id");
                    event.idCourse = rs.getInt("course_id");
                    event.idRoom = rs.getInt("room_id");
                    event.idProfessor = (int) rs.getLong("created_by_professor");
                    event.typeEnum = rs.getString("type_enum");
                    event.notes = rs.getString("notes");
                    event.scheduleId = rs.getInt("schedule_id");

                    Timestamp startTs = rs.getTimestamp("starts_at");
                    Timestamp endTs = rs.getTimestamp("ends_at");

                    if (startTs != null) {
                        LocalDateTime startLdt = startTs.toLocalDateTime();
                        event.date = startLdt.toLocalDate();
                        event.startTime = startLdt.toLocalTime();
                        event.startsAt = startLdt;
                    }
                    if (endTs != null) {
                        LocalDateTime endLdt = endTs.toLocalDateTime();
                        event.endTime = endLdt.toLocalTime();
                        event.endsAt = endLdt;
                    }

                    result.add(event);
                }
            }
        }
        return result;
    }

    public ScheduleResult generateExamScheduleForPeriod(int academicYear, int period) {
        try {
            System.out.println("=== GENERATING EXAM SCHEDULE FOR " +
                (period == 1 ? "WINTER" : "SUMMER") + " PERIOD ===\n");

            int[] semesters;
            if (period == 1) {

                semesters = new int[]{1, 3, 5};
            } else {

                semesters = new int[]{2, 4, 6};
            }

            int totalSuccessful = 0;
            int totalFailed = 0;
            List<FailedCourse> allFailedCourses = new ArrayList<>();
            int mainScheduleId = generateNewScheduleId();

            for (int sem : semesters) {
                System.out.println("\n--- Processing Semester " + sem + " ---\n");

                ScheduleResult result = generateColloquiumScheduleForLockedCourses(academicYear, sem);

                totalSuccessful += result.successfulCourses;
                totalFailed += result.failedCourses;
                allFailedCourses.addAll(result.failedCoursesList);
            }

            ScheduleResult finalResult = new ScheduleResult();
            finalResult.scheduleId = mainScheduleId;
            finalResult.successfulCourses = totalSuccessful;
            finalResult.failedCourses = totalFailed;
            finalResult.failedCoursesList = allFailedCourses;
            finalResult.success = (totalFailed == 0);
            finalResult.message = String.format(
                "Period schedule completed: %d successful, %d failed across %d semesters",
                totalSuccessful, totalFailed, semesters.length
            );

            System.out.println("\n" + "=".repeat(60));
            System.out.println("PERIOD SCHEDULE GENERATION COMPLETED");
            System.out.println("=".repeat(60));
            System.out.println("Period: " + (period == 1 ? "WINTER (Sem 1,3,5)" : "SUMMER (Sem 2,4,6)"));
            System.out.println("Total successful events: " + totalSuccessful);
            System.out.println("Total failed courses: " + totalFailed);
            System.out.println("=".repeat(60));

            return finalResult;

        } catch (Exception e) {
            e.printStackTrace();
            ScheduleResult errorResult = new ScheduleResult();
            errorResult.success = false;
            errorResult.message = "ERROR: " + e.getMessage();
            return errorResult;
        }
    }

    public ScheduleResult generateColloquiumScheduleForLockedCourses(int academicYear, int semester) {
        ScheduleResult result = new ScheduleResult();

        try {
            System.out.println("=== GENERATING COLLOQUIUM AND EXAM SCHEDULE FOR LOCKED COURSES ===\n");
            System.out.println("Academic Year: " + academicYear + " | Semester: " + semester + "\n");

            System.out.println("PHASE 0: Looking for locked schedule...\n");

            Integer lockedScheduleId = findLockedScheduleId();
            if (lockedScheduleId == 0) {
                result.success = false;
                result.message = "ERROR: No locked schedule found! ...";
                System.out.println(result.message);
                return result;
            }

            if (lockedScheduleId == null) {
                result.success = false;
                result.message = "ERROR: No locked schedule found!\n\n" +
                            "REQUIREMENT: A schedule must be locked by admin before generating exam/colloquium schedule.\n\n" +
                            "HOW TO LOCK A SCHEDULE:\n" +
                            "1. Generate course schedule (lectures and exercises)\n" +
                            "2. Review and approve the schedule\n" +
                            "3. Lock the schedule: UPDATE academic_event SET locked_by_admin = TRUE WHERE id = ?\n\n" +
                            "Once locked, the system will use that schedule as reference for exam scheduling.";
                System.out.println(result.message);
                return result;
            }

            System.out.println("✓ Found locked schedule ID: " + lockedScheduleId + "\n");

            List<AcademicEvent> lockedEvents = getEventsByScheduleId(lockedScheduleId);
            System.out.println("✓ Loaded " + lockedEvents.size() + " events from locked schedule\n");

            List<Course> semesterCourses = new ArrayList<>();
            for (Course course : courses.values()) {
                if (course.semester != semester) continue;

                boolean hasExercises = false;
                for (AcademicEvent event : lockedEvents) {

                    if("LAB".equals(event.typeEnum)) event.typeEnum = "EXERCISE";

                    if (event.idCourse == course.idCourse && "EXERCISE".equals(event.typeEnum)) {
                        hasExercises = true;
                        break;
                    }
                }

                if (hasExercises) {
                    semesterCourses.add(course);
                    System.out.println("  ✓ " + course.name + ": Has exercise schedule");
                }
            }

            System.out.println();

            if (semesterCourses.isEmpty()) {
                result.success = false;
                result.message = "ERROR: No courses with exercise schedules found in locked schedule for semester " + semester;
                System.out.println(result.message);
                return result;
            }

            System.out.println("Found " + semesterCourses.size() + " courses with exercises in locked schedule\n");

            int newScheduleId = generateNewScheduleId();
            List<FailedCourse> failedList = new ArrayList<>();

            LocalDate semStart = (semester % 2 != 0) ? winterStart : summerStart;
            if (semStart == null) {
                result.success = false;
                result.message = "ERROR: No active academic year defined";
                return result;
            }

            List<LocalDate> colloquium1Weeks = getWeekDates(academicYear, semester, 5, 7);
            List<LocalDate> colloquium2Weeks = getWeekDates(academicYear, semester, 9, 11);
            List<LocalDate> retakeColloquiumWeeks = getWeekDates(academicYear, semester, 12, 14);

            int colloquium1Count = 0;
            int colloquium2Count = 0;
            int retakeColloquiumCount = 0;

            int weekdayColloquiums = 0;
            int saturdayColloquiums = 0;

            System.out.println("PHASE 1: Scheduling Colloquium 1 (Week 5-7)...\n");

           List<Course> semesterCoursesAdded = new ArrayList<>();

            for (Course course : semesterCourses) {
                if (course.colloquium1Week != null && course.colloquium1Week > 0) {
                    int professorId = findLectureProfessor(course.idCourse);
                    if (professorId == 0) continue;

                    SchedulingResult schedResult = scheduleColloquiumDuringExerciseTime(
                        newScheduleId, course, professorId, colloquium1Weeks,
                        "COLLOQUIUM_1", failedList, lockedEvents
                    );

                    if (schedResult.success) {
                        if (!semesterCoursesAdded.contains(course)) {
                            semesterCoursesAdded.add(course);
                            colloquium1Count++;
                        }
                        weekdayColloquiums += schedResult.weekdayCount;
                        saturdayColloquiums += schedResult.saturdayCount;
                    }
                }
            }

            System.out.println("✓ Colloquium 1: " + colloquium1Count + " courses (" +
                            weekdayColloquiums + " weekday, " + saturdayColloquiums + " Saturday)\n");

            int weekday1 = weekdayColloquiums;
            weekdayColloquiums = 0;
            saturdayColloquiums = 0;

            semesterCoursesAdded.clear();
            System.out.println("PHASE 2: Scheduling Colloquium 2 (Week 9-11)...\n");
            for (Course course : semesterCourses) {
                if (course.colloquium2Week != null && course.colloquium2Week > 0) {
                    int professorId = findLectureProfessor(course.idCourse);
                    if (professorId == 0) continue;

                    SchedulingResult schedResult = scheduleColloquiumDuringExerciseTime(
                        newScheduleId, course, professorId, colloquium2Weeks,
                        "COLLOQUIUM_2", failedList, lockedEvents
                    );

                    if (schedResult.success) {
                        if (!semesterCoursesAdded.contains(course)) {
                            semesterCoursesAdded.add(course);
                            colloquium2Count++;
                        }
                        weekdayColloquiums += schedResult.weekdayCount;
                        saturdayColloquiums += schedResult.saturdayCount;
                    }
                }
            }
            System.out.println("✓ Colloquium 2: " + colloquium2Count + " courses (" +
                            weekdayColloquiums + " weekday, " + saturdayColloquiums + " Saturday)\n");

            int weekday2 = weekdayColloquiums;
            weekdayColloquiums = 0;
            saturdayColloquiums = 0;

            semesterCoursesAdded.clear();
            System.out.println("PHASE 3: Scheduling Retake Colloquiums (Week 12-14)...\n");
            for (Course course : semesterCourses) {
                int professorId = findLectureProfessor(course.idCourse);
                if (professorId == 0) continue;

                SchedulingResult schedResult = scheduleColloquiumDuringExerciseTime(
                    newScheduleId, course, professorId, retakeColloquiumWeeks,
                    "RETAKE_COLLOQUIUM", failedList, lockedEvents
                );

                if (schedResult.success) {
                    if (!semesterCoursesAdded.contains(course)) {
                        semesterCoursesAdded.add(course);
                        retakeColloquiumCount++;
                    }
                    weekdayColloquiums += schedResult.weekdayCount;
                    saturdayColloquiums += schedResult.saturdayCount;

                }
            }
            System.out.println("✓ Retake Colloquiums: " + retakeColloquiumCount + " courses (" +
                            weekdayColloquiums + " weekday, " + saturdayColloquiums + " Saturday)\n");

            int weekday3 = weekdayColloquiums;
            int totalWeekday = weekday1 + weekday2 + weekday3;

            int totalEvents = colloquium1Count + colloquium2Count + retakeColloquiumCount;

            if (totalWeekday == 0 && (colloquium1Count + colloquium2Count + retakeColloquiumCount) > 0) {
                result.success = false;
                result.message = "ERROR: Schedule generation ABORTED!\n\n" +
                            "REASON: All colloquiums were scheduled on SATURDAY only.\n" +
                            "This means exercise time slots from locked schedule are NOT available in target weeks.\n\n" +
                            "LOCKED SCHEDULE: " + lockedScheduleId + "\n" +
                            "TARGET WEEKS: Colloquium 1 (week 7-8), Colloquium 2 (week 13-14), Retake (week 15)\n\n" +
                            "SOLUTION: Verify that locked schedule has exercise slots during the colloquium weeks.";

                System.out.println("\n" + "!".repeat(70));
                System.out.println(result.message);
                System.out.println("!".repeat(70));

                deleteSchedule(newScheduleId);
                return result;
            }

            StringBuilder summary = new StringBuilder();
            summary.append("\n").append("=".repeat(50)).append("\n");
            summary.append("COMPLETE SCHEDULE GENERATION COMPLETED\n");
            summary.append("=".repeat(50)).append("\n");
            summary.append("Schedule ID: ").append(newScheduleId).append("\n");
            summary.append("Based on locked schedule: ").append(lockedScheduleId).append("\n");
            summary.append("Academic Year: ").append(academicYear).append("\n");
            summary.append("Semester: ").append(semester).append("\n\n");
            summary.append("STATISTICS:\n");
            summary.append(" • Colloquium 1: ").append(colloquium1Count).append("\n");
            summary.append(" • Colloquium 2: ").append(colloquium2Count).append("\n");
            summary.append(" • Retake Colloquiums: ").append(retakeColloquiumCount).append("\n");
            summary.append(" • Total events: ").append(totalEvents).append("\n");
            summary.append(" • Weekday colloquiums: ").append(totalWeekday).append("\n");
            summary.append(" • Failed courses: ").append(failedList.size()).append("\n");
            summary.append("=".repeat(50));

            System.out.println(summary.toString());

            loadAcademicEvents();

            result.scheduleId = newScheduleId;
            result.successfulCourses = totalEvents;
            result.failedCourses = failedList.size();
            result.failedCoursesList = failedList;
            result.success = (failedList.size() == 0);
            result.message = result.success ?
                "OK: All colloquiums, exams, and retakes scheduled successfully (based on locked schedule " + lockedScheduleId + ")" :
                "WARNING: Some courses could not be scheduled";

            return result;

        } catch (Exception e) {
            e.printStackTrace();
            result.success = false;
            result.message = "ERROR: " + e.getMessage();
            return result;
        }
    }

    private Integer findLockedScheduleId() throws SQLException {
        String query = "SELECT DISTINCT schedule_id FROM academic_event " +
                    "WHERE locked_by_admin = TRUE AND schedule_id IS NOT NULL " +
                    "ORDER BY schedule_id DESC LIMIT 1";

        try (Statement stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery(query)) {
            if (rs.next()) {
                int scheduleId = rs.getInt("schedule_id");
                System.out.println("✓ Found locked schedule ID: " + scheduleId);
                return scheduleId;
            }
        }
        System.out.println("⚠ No locked schedule found!");
        return null;
    }

    private List<AcademicEvent> getEventsByScheduleId(int scheduleIdFilter) throws SQLException {
    List<AcademicEvent> result = new ArrayList<>();
    String sql = "SELECT id, course_id, created_by_professor, type_enum, starts_at, ends_at, " +
                 "room_id, notes, schedule_id, day " +
                 "FROM academic_event WHERE schedule_id = ? ORDER BY starts_at";

    try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, scheduleIdFilter);
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                AcademicEvent event = new AcademicEvent();
                event.idAcademicEvent = rs.getInt("id");
                event.idCourse = rs.getInt("course_id");
                event.idRoom = rs.getInt("room_id");
                event.idProfessor = (int) rs.getLong("created_by_professor");
                event.typeEnum = rs.getString("type_enum");
                event.notes = rs.getString("notes");
                event.scheduleId = rs.getInt("schedule_id");
                event.day = rs.getString("day");

                Timestamp startTs = rs.getTimestamp("starts_at");
                Timestamp endTs = rs.getTimestamp("ends_at");

                if (startTs != null) {
                    LocalDateTime startLdt = startTs.toLocalDateTime();
                    event.date = startLdt.toLocalDate();
                    event.startTime = startLdt.toLocalTime();
                    event.startsAt = startLdt;
                }

                if (endTs != null) {
                    LocalDateTime endLdt = endTs.toLocalDateTime();
                    event.endTime = endLdt.toLocalTime();
                    event.endsAt = endLdt;
                }

                result.add(event);
            }
        }
    }
    return result;
}

    private static class SchedulingResult {
        boolean success;
        int weekdayCount;
        int saturdayCount;
        Boolean moreThanOneGroup;

        SchedulingResult(boolean success, int weekday, int saturday, Boolean state) {
            this.success = success;
            this.weekdayCount = weekday;
            this.saturdayCount = saturday;
            moreThanOneGroup = state;
        }
    }

    private SchedulingResult scheduleColloquiumDuringExerciseTime(
        int scheduleId,
        Course course,
        int professorId,
        List<LocalDate> availableWeeks,
        String colloquiumType,
        List<FailedCourse> failedList,
        List<AcademicEvent> lockedEvents
    ) {
        try {

            List<AcademicEvent> exerciseSlots = new ArrayList<>();

            for (AcademicEvent event : lockedEvents) {
                if (event.idCourse == course.idCourse) {
                    if ("EXERCISE".equals(event.typeEnum) || "LAB".equals(event.typeEnum)) {
                        exerciseSlots.add(event);
                    }
                }
            }

            List<AcademicEvent> targetSlots;
            String slotType;

            if (!exerciseSlots.isEmpty()) {
                targetSlots = exerciseSlots;
                slotType = "EXERCISE";
                System.out.println("  → " + course.name + ": Found " + exerciseSlots.size() + " EXERCISE groups in locked schedule");
            } else {
                failedList.add(new FailedCourse(course.idCourse, course.name,
                    "No EXERCISE slots found in locked schedule", course.semester));
                System.out.println("  ✗ " + course.name + ": No EXERCISE slots in locked schedule");
                return new SchedulingResult(false, 0, 0, true);
            }

            int successfullyScheduled = 0;
            int weekdayCount = 0;
            int saturdayCount = 0;
            Boolean alreadyAdded = false;

            for (int groupIndex = 0; groupIndex < targetSlots.size(); groupIndex++) {
                AcademicEvent slot = targetSlots.get(groupIndex);

                LocalDate colloquiumDate = null;
                Room selectedRoom = null;
                LocalTime colloquiumStart = slot.startTime;
                LocalTime colloquiumEnd = slot.endTime;
                boolean isSaturday = false;

                for (LocalDate weekDate : availableWeeks) {

                    DayOfWeek[] daysOfWeek = new DayOfWeek[] {
                        DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
                        DayOfWeek.THURSDAY, DayOfWeek.FRIDAY
                    };

                    for (DayOfWeek dow : daysOfWeek) {
                        LocalDate candidateDate = weekDate.with(TemporalAdjusters.nextOrSame(dow));

                        if (!isDateInWeekRange(candidateDate, availableWeeks)) continue;
                        if (isHoliday(candidateDate)) continue;
                        if (candidateDate.getDayOfWeek() == DayOfWeek.SUNDAY) continue;

                        int colloquiumsThisWeek = countTestsInWeek(scheduleId, candidateDate, course);
                        System.out.println(" There's " + colloquiumsThisWeek + " quolloquiums ");
                        if (colloquiumsThisWeek >= 2) continue;

                        Room slotRoom = rooms.get(slot.idRoom);
                        if (slotRoom != null && slotRoom.isActive) {
                            if (!hasConflictForDateInSchedule(scheduleId, candidateDate, slotRoom.idRoom, professorId, colloquiumStart, colloquiumEnd, course))
                            {
                                colloquiumDate = candidateDate;
                                selectedRoom = slotRoom;

                                System.out.println("    ✓ Group " + (groupIndex + 1) + ": Same time/room as " + slotType + " on " + dow + " - " + colloquiumDate + " at " + colloquiumStart + " in room " + slotRoom.idRoom + " with course id: " + course.idCourse);
                                break;
                            }
                        }

                        List<Room> alternativeRooms = getSuitableRooms(false, 20);
                        for (Room altRoom : alternativeRooms) {
                            if (!hasConflictForDateInSchedule(scheduleId, candidateDate, altRoom.idRoom,
                                                            professorId, colloquiumStart, colloquiumEnd,
                                                            course)) {
                                colloquiumDate = candidateDate;
                                selectedRoom = altRoom;
                                System.out.println("    ✓ Group " + (groupIndex + 1) + ": Same time on " + dow + ", different room");
                                break;
                            }
                        }

                        if (colloquiumDate != null) break;
                    }

                    if (colloquiumDate != null) break;
                }

                if (colloquiumDate == null) {
                    System.out.println("    → Group " + (groupIndex + 1) + ": Trying other weekday slots...");

                    for (LocalDate weekDate : availableWeeks) {
                        DayOfWeek[] daysOfWeek = new DayOfWeek[] { DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY };
                        for (DayOfWeek dow : daysOfWeek) {
                            LocalDate candidateDate = weekDate.with(TemporalAdjusters.nextOrSame(dow));

                            if (!isDateInWeekRange(candidateDate, availableWeeks)) continue;
                            if (isHoliday(candidateDate)) continue;
                            if (countTestsInWeek(scheduleId, candidateDate, course) >= 2) continue;

                            LocalTime[] timeSlots = {
                                LocalTime.of(8, 0), LocalTime.of(8, 15), LocalTime.of(8, 30), LocalTime.of(8, 45),
                                LocalTime.of(9, 0), LocalTime.of(9, 15), LocalTime.of(9, 30), LocalTime.of(9, 45),
                                LocalTime.of(10, 0), LocalTime.of(10, 15), LocalTime.of(10, 30), LocalTime.of(10, 45),
                                LocalTime.of(11, 0), LocalTime.of(11, 15), LocalTime.of(11, 30), LocalTime.of(11, 45),
                                LocalTime.of(12, 0), LocalTime.of(12, 15), LocalTime.of(12, 30), LocalTime.of(12, 45),
                                LocalTime.of(13, 0), LocalTime.of(13, 15), LocalTime.of(13, 30), LocalTime.of(13, 45),
                                LocalTime.of(14, 0), LocalTime.of(14, 15), LocalTime.of(14, 30), LocalTime.of(14, 45),
                                LocalTime.of(15, 0), LocalTime.of(15, 15), LocalTime.of(15, 30), LocalTime.of(15, 45),
                                LocalTime.of(16, 0), LocalTime.of(16, 15), LocalTime.of(16, 30), LocalTime.of(16, 45),
                                LocalTime.of(17, 0), LocalTime.of(17, 15), LocalTime.of(17, 30), LocalTime.of(17, 45),
                                LocalTime.of(18, 0), LocalTime.of(18, 15), LocalTime.of(18, 30), LocalTime.of(18, 45)
                            };

                            for (LocalTime start : timeSlots) {
                                LocalTime end = start.plusHours(2);

                                List<Room> availableRooms = getSuitableRooms(false, 20);
                                for (Room room : availableRooms) {
                                    if (!hasConflictForDateInSchedule(scheduleId, candidateDate, room.idRoom,
                                                                    professorId, start, end,
                                                                    course)) {
                                        colloquiumDate = candidateDate;
                                        selectedRoom = room;
                                        colloquiumStart = start;
                                        colloquiumEnd = end;
                                        System.out.println("    ✓ Group " + (groupIndex + 1) + ": Weekday slot at " + start + " (" + getCroatianDayName(dow) + ")");
                                        break;
                                    }
                                }
                                if (colloquiumDate != null) break;
                            }
                            if (colloquiumDate != null) break;
                        }
                        if (colloquiumDate != null) break;
                    }
                }

                if (colloquiumDate == null) {
                    System.out.println("    → Group " + (groupIndex + 1) + ": Trying Saturday backup...");

                    for (LocalDate weekDate : availableWeeks) {
                        LocalDate saturday = weekDate.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY));

                        if (isHoliday(saturday)) continue;
                        if (countTestsInWeek(scheduleId, saturday, course) >= 2) continue;

                        List<Room> availableRooms = getSuitableRooms(false, 20);
                        for (Room room : availableRooms) {
                            if (!hasConflictForDateInSchedule(scheduleId, saturday, room.idRoom,
                                                            professorId, colloquiumStart, colloquiumEnd,
                                                            course)) {
                                colloquiumDate = saturday;
                                selectedRoom = room;
                                isSaturday = true;
                                System.out.println("    ✓ Group " + (groupIndex + 1) + ": Saturday backup");
                                break;
                            }
                        }
                        if (colloquiumDate != null) break;
                    }
                }

                if (colloquiumDate == null || selectedRoom == null) {
                    System.out.println("    ✗ Group " + (groupIndex + 1) + ": Could not find slot");
                    continue;
                }

                LocalDateTime startsAt = LocalDateTime.of(colloquiumDate, colloquiumStart);
                LocalDateTime endsAt = LocalDateTime.of(colloquiumDate, colloquiumEnd);
                String dayName = getCroatianDayName(colloquiumDate.getDayOfWeek());
                String notes = "Group " + (groupIndex + 1) + " - replaces " + slotType;

                saveColloquiumToDatabase(scheduleId, course.idCourse, professorId, dayName,
                                        startsAt, endsAt, selectedRoom.idRoom, colloquiumType, notes);

                if(!alreadyAdded){
                    alreadyAdded = true;
                }
                successfullyScheduled++;
                if (isSaturday) {
                    saturdayCount++;
                } else {
                    weekdayCount++;
                }
            }

            if (successfullyScheduled == 0) {
                failedList.add(new FailedCourse(course.idCourse, course.name,
                    "Could not schedule any colloquium groups", course.semester));
                return new SchedulingResult(false, 0, 0, true);
            }

            return new SchedulingResult(true, weekdayCount, saturdayCount, true);

        } catch (Exception e) {
            failedList.add(new FailedCourse(course.idCourse, course.name,
                "Exception: " + e.getMessage(), course.semester));
            return new SchedulingResult(false, 0, 0, false);
        }
    }

    private boolean isDateInWeekRange(LocalDate date, List<LocalDate> weekDates) {
        if (weekDates.isEmpty()) return false;

        LocalDate firstDate = weekDates.get(0);
        LocalDate lastDate = weekDates.get(weekDates.size() - 1);
        return !date.isBefore(firstDate) && !date.isAfter(lastDate);
    }

    private boolean isHoliday(LocalDate date) {
        for (Holiday holiday : holidays) {
            if (holiday.date.equals(date)) {
                return true;
            }
        }
        return false;
    }

    private int countTestsInWeek(int scheduleId, LocalDate date, Course course) {
        LocalDate weekStart = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate weekEnd = date.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));

        int count = 0;
        List<Integer> couresIds = new ArrayList<Integer>();

        for (AcademicEvent event : academicEvents.values()) {
            if (event.scheduleId == scheduleId && event.date != null) {
                if (!event.date.isBefore(weekStart) && !event.date.isAfter(weekEnd)) {
                    if (event.typeEnum != null && (event.typeEnum.contains("COLLOQUIUM") || event.typeEnum.contains("EXAM"))) {
                        if(event.idCourse == course.idCourse) continue;
                        if(couresIds.contains(event.idCourse)) continue;
                        couresIds.add(event.idCourse);
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private void deleteSchedule(int scheduleId) throws SQLException {
        String delete1 = "DELETE FROM academic_event WHERE schedule_id = ?";
        String delete2 = "DELETE FROM schedule WHERE id = ?";

        try (PreparedStatement ps1 = conn.prepareStatement(delete1)) {
            ps1.setInt(1, scheduleId);
            ps1.executeUpdate();
        }

        try (PreparedStatement ps2 = conn.prepareStatement(delete2)) {
            ps2.setInt(1, scheduleId);
            ps2.executeUpdate();
        }

        System.out.println("Rolled back schedule ID: " + scheduleId);
    }

    private List<LocalDate> getWeekDates(int academicYear, int semester, int startWeek, int endWeek) {
        List<LocalDate> dates = new ArrayList<>();

        LocalDate semStart = (semester % 2 != 0) ? winterStart : summerStart;
        if (semStart == null) return dates;

        LocalDate weekStart = semStart.plusWeeks(startWeek - 1);
        LocalDate weekEnd = semStart.plusWeeks(endWeek);

        Set<DayOfWeek> targetDays = Set.of(
            DayOfWeek.MONDAY,
            DayOfWeek.TUESDAY,
            DayOfWeek.WEDNESDAY,
            DayOfWeek.THURSDAY,
            DayOfWeek.FRIDAY,
            DayOfWeek.SATURDAY,
            DayOfWeek.SUNDAY
        );

        LocalDate current = weekStart;
        while (!current.isAfter(weekEnd)) {
            if (targetDays.contains(current.getDayOfWeek())) {
                dates.add(current);
            }
            current = current.plusDays(1);
        }

        return dates;
    }

    private void saveColloquiumToDatabase(int scheduleId, int courseId, int professorId,
                                        String day, LocalDateTime startsAt, LocalDateTime endsAt,
                                        int roomId, String typeEnum, String notes) throws SQLException {
        String insert = "INSERT INTO academic_event (course_id, created_by_professor, type_enum, " +
                    "starts_at, ends_at, room_id, is_published, locked_by_admin, schedule_id, day, notes) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (PreparedStatement pstmt = conn.prepareStatement(insert)) {
            pstmt.setInt(1, courseId);
            pstmt.setLong(2, professorId);
            pstmt.setString(3, typeEnum);
            pstmt.setTimestamp(4, Timestamp.valueOf(startsAt));
            pstmt.setTimestamp(5, Timestamp.valueOf(endsAt));
            pstmt.setInt(6, roomId);
            pstmt.setBoolean(7, true);
            pstmt.setBoolean(8, false);
            pstmt.setInt(9, scheduleId);
            pstmt.setString(10, day);
            pstmt.setString(11, notes);
            pstmt.executeUpdate();

            AcademicEvent newEvent = new AcademicEvent();
            newEvent.idCourse = courseId;
            newEvent.idProfessor = professorId;
            newEvent.typeEnum = typeEnum;
            newEvent.startsAt = startsAt;
            newEvent.endsAt = endsAt;
            newEvent.date = startsAt.toLocalDate();
            newEvent.startTime = startsAt.toLocalTime();
            newEvent.endTime = endsAt.toLocalTime();
            newEvent.idRoom = roomId;
            newEvent.scheduleId = scheduleId;
            newEvent.day = day;
            newEvent.notes = notes;
            academicEvents.put(newEvent.hashCode(), newEvent);
        }
    }

    private boolean hasConflictForDateInSchedule(int scheduleId, LocalDate date, int roomId,
                                                int professorId, LocalTime startTime, LocalTime endTime,
                                                Course course) {
        for (AcademicEvent event : academicEvents.values()) {

            if (event.scheduleId != scheduleId) continue;

            if (event.date == null || !event.date.equals(date)) continue;

            if (event.startTime == null || event.endTime == null) continue;

            boolean timeOverlap = startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime);
            if (!timeOverlap) continue;

            if (event.idRoom == roomId) return true;

            if (event.idProfessor == professorId) return true;

            Course eventCourse = courses.get(event.idCourse);
            if (eventCourse != null && eventCourse.semester == course.semester) {
                return true;
            }
        }

        return false;
    }

    public ScheduleResult generateSixSchedulesWithDifferentPriorities() {
        ScheduleResult result = new ScheduleResult();
        try {
            System.out.println("=== GENERATING 6 SCHEDULES WITH DIFFERENT YEAR PRIORITIES ===\n");

            preloadStaticLookups();
            eventsByScheduleIdThisRun = new HashMap<>();
            ScheduleProgress.write(0, 6, 0, courses.size(), "Priprema generisanja...", false, null, null);

            conn.setAutoCommit(false);

            int[][] priorityOrders = {
                    { 1, 2, 3 },
                    { 1, 3, 2 },
                    { 2, 1, 3 },
                    { 2, 3, 1 },
                    { 3, 1, 2 },
                    { 3, 2, 1 }
            };

            List<Integer> generatedScheduleIds = new ArrayList<>();
            int successCount = 0;
            int failCount = 0;
            List<FailedCourse> allFailedCourses = new ArrayList<>();

            for (int i = 0; i < 6; i++) {
                int[] priorityOrder = priorityOrders[i];
                System.out.println("\n>>> SCHEDULE " + (i + 1) + " <<<");
                System.out.println("Priority Order: Year " + priorityOrder[0] + " → Year " +
                        priorityOrder[1] + " → Year " + priorityOrder[2]);
                System.out.println("─".repeat(50));

                currentScheduleIndex = i + 1;
                currentCourseCounter = 0;
                ScheduleProgress.write(currentScheduleIndex, 6, 0, courses.size(),
                        "Raspored " + currentScheduleIndex + "/6 u toku...", false, null, null);

                int scheduleId = generateScheduleWithYearPriority(priorityOrder, allFailedCourses);
                if (scheduleId > 0) {
                    generatedScheduleIds.add(scheduleId);
                    successCount++;
                    System.out.println("✓ Schedule " + (i + 1) + " completed with ID: " + scheduleId);
                } else {
                    failCount++;
                    System.out.println("✗ Schedule " + (i + 1) + " failed to generate");
                }
            }

            StringBuilder summary = new StringBuilder();
            summary.append("\n").append("=".repeat(50)).append("\n");
            summary.append("GENERATION COMPLETE\n");
            summary.append("=".repeat(50)).append("\n");
            summary.append("Successfully generated: ").append(successCount).append("/6 schedules\n\n");

            for (int i = 0; i < generatedScheduleIds.size(); i++) {
                summary.append("Schedule ").append(i + 1).append(": ID = ").append(generatedScheduleIds.get(i));
                int[] order = priorityOrders[i];
                summary.append(" | Priority: ").append(order[0]).append("→")
                        .append(order[1]).append("→").append(order[2]).append("\n");
            }
            summary.append("=".repeat(50));

            System.out.println(summary.toString());

            loadAcademicEvents();

            result.scheduleId = generatedScheduleIds.isEmpty() ? 0 : generatedScheduleIds.get(0);
            result.successfulCourses = successCount;
            result.failedCourses = failCount;
            result.failedCoursesList = allFailedCourses;
            result.success = (failCount == 0);

            if (failCount > 0) {
                result.message = "WARNING: Generated " + successCount + "/6 schedules. " +
                            allFailedCourses.size() + " courses failed";
            } else {
                result.message = "Ispravno generisani svi rasporedi";
            }

            conn.commit();
            ScheduleProgress.write(6, 6, courses.size(), courses.size(), result.message, true, result.success, null);
            return result;

        } catch (Exception e) {
            try {
                conn.rollback();
            } catch (SQLException rollbackEx) {
                System.err.println("Greska pri rollback-u: " + rollbackEx.getMessage());
            }
            result.success = false;
            result.message = "ERROR: " + e.getMessage();
            e.printStackTrace();
            ScheduleProgress.write(currentScheduleIndex, 6, currentCourseCounter, courses.size(),
                    result.message, true, false, e.getMessage());
            return result;
        } finally {
            try {
                conn.setAutoCommit(true);
            } catch (SQLException autoCommitEx) {
                System.err.println("Greska pri vracanju autoCommit: " + autoCommitEx.getMessage());
            }
        }
    }

    private int generateScheduleWithYearPriority(int[] yearPriorityOrder,
                                             List<FailedCourse> failedList) throws SQLException {
        int scheduleId = generateNewScheduleId();

        Map<Integer, List<Course>> coursesByYear = new HashMap<>();
        for (int year = 1; year <= 3; year++) {
            coursesByYear.put(year, new ArrayList<>());
        }

        for (Course course : courses.values()) {

            int year = (course.semester + 1) / 2;

            if (year < 1)
                year = 1;
            if (year > 3)
                year = 3;
            coursesByYear.get(year).add(course);
        }

        int totalScheduled = 0;

        System.out.println("Phase 1: Scheduling LAB classes...");

        for (int priorityYear : yearPriorityOrder) {
            List<Course> yearCourses = coursesByYear.get(priorityYear);
            for (Course course : yearCourses) {
                if (course.labsPerWeek > 0) {
                    String result = scheduleCourseForSchedule(scheduleId, course, failedList);
                    if (result.equals("OK")) {
                        totalScheduled++;
                    }
                }
            }
        }

        for (int year = 1; year <= 3; year++) {
            List<Course> yearCourses = coursesByYear.get(year);
            for (Course course : yearCourses) {
                if (course.labsPerWeek > 0 &&
                        !isAlreadyScheduledInSchedule(scheduleId, course.idCourse)) {
                    String result = scheduleCourseForSchedule(scheduleId, course, failedList);
                    if (result.equals("OK")) {
                        totalScheduled++;
                    }
                }
            }
        }

        System.out.println("Phase 2: Scheduling NON-LAB classes...");

        for (int priorityYear : yearPriorityOrder) {
            List<Course> yearCourses = coursesByYear.get(priorityYear);
            for (Course course : yearCourses) {
                if (course.labsPerWeek == 0 && !isOnlineClass(course)) {
                    String result = scheduleCourseForSchedule(scheduleId, course, failedList);
                    if (result.equals("OK")) {
                        totalScheduled++;
                    }
                }
            }
        }

        for (int year = 1; year <= 3; year++) {
            List<Course> yearCourses = coursesByYear.get(year);
            for (Course course : yearCourses) {
                if (course.labsPerWeek == 0 && !isOnlineClass(course) &&
                        !isAlreadyScheduledInSchedule(scheduleId, course.idCourse)) {
                    String result = scheduleCourseForSchedule(scheduleId, course, failedList);
                    if (result.equals("OK")) {
                        totalScheduled++;
                    }
                }
            }
        }

        System.out.println("Phase 3: Scheduling ONLINE classes...");

        for (int priorityYear : yearPriorityOrder) {
            List<Course> yearCourses = coursesByYear.get(priorityYear);
            for (Course course : yearCourses) {
                if (isOnlineClass(course)) {
                    String result = scheduleCourseForSchedule(scheduleId, course, failedList);
                    if (result.equals("OK")) {
                        totalScheduled++;
                    }
                }
            }
        }

        for (int year = 1; year <= 3; year++) {
            List<Course> yearCourses = coursesByYear.get(year);
            for (Course course : yearCourses) {
                if (isOnlineClass(course) &&
                        !isAlreadyScheduledInSchedule(scheduleId, course.idCourse)) {
                    String result = scheduleCourseForSchedule(scheduleId, course, failedList);
                    if (result.equals("OK")) {
                        totalScheduled++;
                    }
                }
            }
        }

        System.out.println("Total courses scheduled: " + totalScheduled);
        return scheduleId;
    }

    private boolean isAlreadyScheduledInSchedule(int scheduleId, int courseId) {
        List<AcademicEvent> events = eventsByScheduleIdThisRun.get(scheduleId);
        if (events == null) {
            return false;
        }
        for (AcademicEvent event : events) {
            if (event.idCourse == courseId) {
                return true;
            }
        }
        return false;
    }

    private String scheduleCourseForSchedule(int scheduleId, Course course,
                                            List<FailedCourse> failedList) {
        try {
            if (course == null) {
                failedList.add(new FailedCourse(0, "Unknown", "Course is null", 0));
                return "SKIP";
            }

            currentCourseCounter++;
            ScheduleProgress.write(currentScheduleIndex, 6, currentCourseCounter, courses.size(),
                    "Raspored " + currentScheduleIndex + "/6 • Predmet: " + course.name, false, null, null);

            if (isAlreadyScheduledInSchedule(scheduleId, course.idCourse)) {
                return "ALREADY_SCHEDULED";
            }

            int totalHours = course.getTotalHoursPerWeek();
            if (totalHours < 4 || totalHours > 6) {
                failedList.add(new FailedCourse(course.idCourse, course.name,
                    "Invalid hours: " + totalHours + " (must be 4-6)", course.semester));
                return "SKIP";
            }

            int lectureProfId = findLectureProfessor(course.idCourse);
            if (lectureProfId == 0) {
                failedList.add(new FailedCourse(course.idCourse, course.name,
                    "No professor assigned", course.semester));
                return "SKIP";
            }

            int exerciseProfId = findExerciseProfessor(course.idCourse);
            if (exerciseProfId == 0) {
                exerciseProfId = lectureProfId;
            }

            List<String> availableDays = getPreferredDaysForCourse(lectureProfId, course.idCourse);
            if (availableDays.isEmpty()) {
                availableDays.addAll(Arrays.asList("ponedeljak", "utorak", "srijeda", "cetvrtak", "petak"));
            }

            int lectureMinCapacity = (course.expectedStudents != null && course.expectedStudents > 0)
                    ? course.expectedStudents : 30;
            int labMinCapacity = (course.expectedStudents != null && course.expectedStudents > 0)
                    ? Math.min(course.expectedStudents, 20) : 20;
            List<Room> lectureRooms = getSuitableRooms(course.requiresComputerLab, lectureMinCapacity);
            List<Room> labRooms = getSuitableRooms(true, labMinCapacity);

            if (!course.isOnline && lectureRooms.isEmpty()) {
                return "SKIP: No lecture rooms available";
            }

            if (course.labsPerWeek > 0 && labRooms.isEmpty()) {
                labRooms = lectureRooms;
            }

            if (course.isOnline) {
                Room virtualRoom = new Room();
                virtualRoom.idRoom = 0;
                virtualRoom.code = "ONLINE";
                virtualRoom.capacity = Integer.MAX_VALUE;
                virtualRoom.isComputerLab = true;
                virtualRoom.isActive = true;
                lectureRooms = new ArrayList<>(List.of(virtualRoom));
                labRooms = new ArrayList<>(List.of(virtualRoom));
            }

            int addedTerms = scheduleAsTwoDaysWithinSchedule(scheduleId, course,
                    lectureProfId, exerciseProfId,
                    availableDays, lectureRooms, labRooms);

            if (addedTerms == 0 && totalHours == 4) {
                addedTerms = scheduleAsOneBlockWithinSchedule(scheduleId, course, lectureProfId,
                        availableDays, lectureRooms);
            }

            if (addedTerms > 0) {
                if (course.parallelGroups > 1) {
                    scheduleParallelGroups(scheduleId, course, lectureRooms, labRooms);
                }
                return "OK";
            }

            failedList.add(new FailedCourse(course.idCourse, course.name,
                "Could not find suitable time slots", course.semester));
            return "FAILED";

        } catch (SQLException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private List<Integer> getAllProfessorsForRole(int courseId, boolean isAssistant) throws SQLException {
        List<Integer> profs = courseProfessorsByCourseAndRole.get(courseId + "_" + isAssistant);
        return profs != null ? new ArrayList<>(profs) : new ArrayList<>();
    }

    private boolean hasRoomOrProfessorConflictInSchedule(int scheduleId, String day, int roomId,
            int professorId, LocalTime startTime, LocalTime endTime) {
        List<AcademicEvent> scheduleEvents = eventsByScheduleIdThisRun.getOrDefault(scheduleId, Collections.emptyList());
        for (AcademicEvent event : scheduleEvents) {
            if (day == null || event.day == null || !event.day.equals(day)) continue;
            if (startTime == null || endTime == null || event.startTime == null || event.endTime == null) continue;

            boolean overlap = startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime);
            if (!overlap) continue;

            if (roomId > 0 && event.idRoom == roomId) return true;
            if (event.idProfessor == professorId) return true;
        }
        return false;
    }

    private void scheduleParallelGroups(int scheduleId, Course course,
            List<Room> lectureRooms, List<Room> labRooms) throws SQLException {

        Map<String, List<AcademicEvent>> blocks = new LinkedHashMap<>();
        for (AcademicEvent e : eventsByScheduleIdThisRun.getOrDefault(scheduleId, Collections.emptyList())) {
            if (e.idCourse == course.idCourse) {
                String key = e.day + "|" + e.typeEnum;
                blocks.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
            }
        }
        if (blocks.isEmpty()) {
            return;
        }

        List<Integer> lectureProfs = getAllProfessorsForRole(course.idCourse, false);
        List<Integer> assistantProfs = getAllProfessorsForRole(course.idCourse, true);

        for (int group = 2; group <= course.parallelGroups; group++) {
            for (List<AcademicEvent> blockEvents : blocks.values()) {
                blockEvents.sort((a, b) -> a.startTime.compareTo(b.startTime));
                AcademicEvent first = blockEvents.get(0);
                boolean isAssistantRole = "EXERCISE".equals(first.typeEnum) || "LAB".equals(first.typeEnum);

                List<Integer> candidateProfs = isAssistantRole ? assistantProfs : lectureProfs;
                if (candidateProfs.isEmpty()) {
                    candidateProfs = isAssistantRole ? lectureProfs : assistantProfs;
                }
                if (candidateProfs.isEmpty()) {
                    continue;
                }
                int altProfId = candidateProfs.get((group - 1) % candidateProfs.size());

                List<Room> candidateRooms = "LECTURE".equals(first.typeEnum)
                        ? lectureRooms
                        : (course.labsPerWeek > 0 ? labRooms : lectureRooms);

                Room chosenRoom = null;
                for (Room candidate : orderRoomsByLoad(scheduleId, candidateRooms)) {
                    boolean ok = true;
                    for (AcademicEvent ev : blockEvents) {
                        if (hasRoomOrProfessorConflictInSchedule(scheduleId, ev.day, candidate.idRoom, altProfId,
                                ev.startTime, ev.endTime)
                                || isRoomOccupiedExternally(candidate.idRoom, ev.day, ev.startTime, ev.endTime)) {
                            ok = false;
                            break;
                        }
                    }
                    if (ok) {
                        chosenRoom = candidate;
                        break;
                    }
                }

                if (chosenRoom == null) {
                    continue;
                }

                int roomIdToUse = chosenRoom.idRoom;
                for (AcademicEvent ev : blockEvents) {
                    LocalDateTime startsAt = convertDayToDate(ev.day, ev.startTime);
                    LocalDateTime endsAt = convertDayToDate(ev.day, ev.endTime);
                    saveToAcademicEvent(scheduleId, course.idCourse, altProfId, ev.day, startsAt, endsAt,
                            roomIdToUse, ev.typeEnum);
                    addEventToCache(course.idCourse, roomIdToUse, altProfId, ev.day, ev.startTime, ev.endTime,
                            ev.typeEnum, scheduleId);
                }
            }
        }
    }

    private static final int MAX_DAILY_HOURS_PER_SEMESTER = 6;

    private int getSemesterHoursOnDay(int scheduleId, int semester, String day) {
        List<LocalTime[]> intervals = new ArrayList<>();
        List<AcademicEvent> scheduleEvents = eventsByScheduleIdThisRun.getOrDefault(scheduleId, Collections.emptyList());
        for (AcademicEvent event : scheduleEvents) {
            if (day == null || event.day == null || !event.day.equals(day)) continue;
            if (event.startTime == null || event.endTime == null) continue;
            Course c = courses.get(event.idCourse);
            if (c == null || c.semester != semester) continue;
            intervals.add(new LocalTime[]{event.startTime, event.endTime});
        }
        if (intervals.isEmpty()) {
            return 0;
        }
        intervals.sort((a, b) -> a[0].compareTo(b[0]));
        long totalMinutes = 0;
        LocalTime curStart = intervals.get(0)[0];
        LocalTime curEnd = intervals.get(0)[1];
        for (int i = 1; i < intervals.size(); i++) {
            LocalTime[] iv = intervals.get(i);
            if (!iv[0].isAfter(curEnd)) {
                if (iv[1].isAfter(curEnd)) curEnd = iv[1];
            } else {
                totalMinutes += Duration.between(curStart, curEnd).toMinutes();
                curStart = iv[0];
                curEnd = iv[1];
            }
        }
        totalMinutes += Duration.between(curStart, curEnd).toMinutes();
        return (int) Math.round(totalMinutes / 60.0);
    }

    private boolean wouldExceedDailyCap(int scheduleId, int semester, String day, int blockHours) {
        return getSemesterHoursOnDay(scheduleId, semester, day) + blockHours > MAX_DAILY_HOURS_PER_SEMESTER;
    }

    private List<String> sortDaysByLoad(int scheduleId, int semester, List<String> days) {
        List<String> sorted = new ArrayList<>(days);
        sorted.sort(Comparator.comparingInt(d -> getSemesterHoursOnDay(scheduleId, semester, d)));
        return sorted;
    }

    private int scheduleAsTwoDaysWithinSchedule(int scheduleId, Course course,
            int lectureProfId, int exerciseProfId,
            List<String> days, List<Room> lectureRooms,
            List<Room> labRooms) throws SQLException {
        String lectureDay = null;
        String exerciseDay = null;
        Room lectureRoom = null;
        Room exerciseRoom = null;
        LocalTime lectureStart = null;
        LocalTime exerciseStart = null;

        List<String> daysByLoad = sortDaysByLoad(scheduleId, course.semester, days);

        lectureRooms = orderRoomsByLoad(scheduleId, lectureRooms);
        labRooms = orderRoomsByLoad(scheduleId, labRooms);

        for (String day : daysByLoad) {
            if (wouldExceedDailyCap(scheduleId, course.semester, day, course.lecturesPerWeek)) {
                continue;
            }
            for (Room room : lectureRooms) {
                for (int hour = 8; hour <= 17 - course.lecturesPerWeek; hour++) {
                    LocalTime start = LocalTime.of(hour, 0);
                    LocalTime end = start.plusHours(course.lecturesPerWeek);

                    if (!hasConflictInSchedule(scheduleId, day, room.idRoom, lectureProfId, start, end,
                            course.semester)
                            && !isRoomOccupiedExternally(room.idRoom, day, start, end)) {
                        lectureDay = day;
                        lectureRoom = room;
                        lectureStart = start;
                        break;
                    }
                }
                if (lectureDay != null)
                    break;
            }
            if (lectureDay != null)
                break;
        }

        if (lectureDay == null) {
            return 0;
        }

        int exerciseHours = course.exercisesPerWeek + course.labsPerWeek;
        List<Room> exerciseRoomList = course.labsPerWeek > 0 ? labRooms : lectureRooms;

        for (String day : daysByLoad) {
            if (day.equals(lectureDay))
                continue;
            if (wouldExceedDailyCap(scheduleId, course.semester, day, exerciseHours)) {
                continue;
            }

            for (Room room : exerciseRoomList) {
                for (int hour = 8; hour <= 17 - exerciseHours; hour++) {
                    LocalTime start = LocalTime.of(hour, 0);
                    LocalTime end = start.plusHours(exerciseHours);

                    if (!hasConflictInSchedule(scheduleId, day, room.idRoom, exerciseProfId, start, end,
                            course.semester)
                            && !isRoomOccupiedExternally(room.idRoom, day, start, end)) {
                        exerciseDay = day;
                        exerciseRoom = room;
                        exerciseStart = start;
                        break;
                    }
                }
                if (exerciseDay != null)
                    break;
            }
            if (exerciseDay != null)
                break;
        }

        if (exerciseDay == null) {
            return 0;
        }

        LocalTime currentTime = lectureStart;
        for (int i = 0; i < course.lecturesPerWeek; i++) {
            LocalDateTime startsAt = convertDayToDate(lectureDay, currentTime);
            LocalDateTime endsAt = startsAt.plusHours(1);
            saveToAcademicEvent(scheduleId, course.idCourse, lectureProfId,
                    lectureDay, startsAt, endsAt, lectureRoom.idRoom, "LECTURE");
            addEventToCache(course.idCourse, lectureRoom.idRoom, lectureProfId,
                    lectureDay, currentTime, currentTime.plusHours(1), "LECTURE", scheduleId);
            currentTime = currentTime.plusHours(1);
        }

        currentTime = exerciseStart;
        for (int i = 0; i < course.exercisesPerWeek; i++) {
            LocalDateTime startsAt = convertDayToDate(exerciseDay, currentTime);
            LocalDateTime endsAt = startsAt.plusHours(1);
            saveToAcademicEvent(scheduleId, course.idCourse, exerciseProfId,
                    exerciseDay, startsAt, endsAt, exerciseRoom.idRoom, "EXERCISE");
            addEventToCache(course.idCourse, exerciseRoom.idRoom, exerciseProfId,
                    exerciseDay, currentTime, currentTime.plusHours(1), "EXERCISE", scheduleId);
            currentTime = currentTime.plusHours(1);
        }

        for (int i = 0; i < course.labsPerWeek; i++) {
            LocalDateTime startsAt = convertDayToDate(exerciseDay, currentTime);
            LocalDateTime endsAt = startsAt.plusHours(1);
            saveToAcademicEvent(scheduleId, course.idCourse, exerciseProfId,
                    exerciseDay, startsAt, endsAt, exerciseRoom.idRoom, "LAB");
            addEventToCache(course.idCourse, exerciseRoom.idRoom, exerciseProfId,
                    exerciseDay, currentTime, currentTime.plusHours(1), "LAB", scheduleId);
            currentTime = currentTime.plusHours(1);
        }

        return 2;
    }

    private int scheduleAsOneBlockWithinSchedule(int scheduleId, Course course, int professorId,
            List<String> days, List<Room> rooms) throws SQLException {
        int totalHours = course.getTotalHoursPerWeek();
        List<String> daysByLoad = sortDaysByLoad(scheduleId, course.semester, days);
        List<Room> roomsByLoad = orderRoomsByLoad(scheduleId, rooms);

        for (String day : daysByLoad) {
            if (wouldExceedDailyCap(scheduleId, course.semester, day, totalHours)) {
                continue;
            }
            for (Room room : roomsByLoad) {
                for (int hour = 8; hour <= 17 - totalHours; hour++) {
                    LocalTime startTime = LocalTime.of(hour, 0);
                    LocalTime endTime = startTime.plusHours(totalHours);

                    if (!hasConflictInSchedule(scheduleId, day, room.idRoom, professorId, startTime, endTime,
                            course.semester)
                            && !isRoomOccupiedExternally(room.idRoom, day, startTime, endTime)) {

                        LocalTime currentTime = startTime;

                        for (int i = 0; i < course.lecturesPerWeek; i++) {
                            LocalDateTime startsAt = convertDayToDate(day, currentTime);
                            LocalDateTime endsAt = startsAt.plusHours(1);
                            saveToAcademicEvent(scheduleId, course.idCourse, professorId,
                                    day, startsAt, endsAt, room.idRoom, "LECTURE");
                            addEventToCache(course.idCourse, room.idRoom, professorId,
                                    day, currentTime, currentTime.plusHours(1), "LECTURE", scheduleId);
                            currentTime = currentTime.plusHours(1);
                        }

                        for (int i = 0; i < course.exercisesPerWeek; i++) {
                            LocalDateTime startsAt = convertDayToDate(day, currentTime);
                            LocalDateTime endsAt = startsAt.plusHours(1);
                            saveToAcademicEvent(scheduleId, course.idCourse, professorId,
                                    day, startsAt, endsAt, room.idRoom, "EXERCISE");
                            addEventToCache(course.idCourse, room.idRoom, professorId,
                                    day, currentTime, currentTime.plusHours(1), "EXERCISE", scheduleId);
                            currentTime = currentTime.plusHours(1);
                        }

                        for (int i = 0; i < course.labsPerWeek; i++) {
                            LocalDateTime startsAt = convertDayToDate(day, currentTime);
                            LocalDateTime endsAt = startsAt.plusHours(1);
                            saveToAcademicEvent(scheduleId, course.idCourse, professorId,
                                    day, startsAt, endsAt, room.idRoom, "LAB");
                            addEventToCache(course.idCourse, room.idRoom, professorId,
                                    day, currentTime, currentTime.plusHours(1), "LAB", scheduleId);
                            currentTime = currentTime.plusHours(1);
                        }

                        return 1;
                    }
                }
            }
        }

        return 0;
    }

    private boolean hasConflictInSchedule(int scheduleId, String day, int roomId, int professorId,
            LocalTime startTime, LocalTime endTime, int courseSemester) {
        List<AcademicEvent> scheduleEvents = eventsByScheduleIdThisRun.getOrDefault(scheduleId, Collections.emptyList());
        for (AcademicEvent event : scheduleEvents) {

            boolean dayMatch = (day != null && event.day != null && event.day.equals(day));
            if (!dayMatch) {
                continue;
            }

            boolean timeOverlap = false;
            if (startTime != null && endTime != null && event.startTime != null && event.endTime != null) {
                timeOverlap = startTime.isBefore(event.endTime) && endTime.isAfter(event.startTime);
            }

            if (!timeOverlap) {
                continue;
            }

            if (roomId > 0 && event.idRoom == roomId) {
                return true;
            }

            if (event.idProfessor == professorId) {
                return true;
            }

            Course eventCourse = courses.get(event.idCourse);
            if (eventCourse != null && eventCourse.semester == courseSemester) {
                return true;
            }
        }

        return false;
    }

    private String getCroatianDayName(DayOfWeek dow) {
        switch (dow) {
            case MONDAY: return "ponedeljak";
            case TUESDAY: return "utorak";
            case WEDNESDAY: return "srijeda";
            case THURSDAY: return "cetvrtak";
            case FRIDAY: return "petak";
            case SATURDAY: return "subota";
            case SUNDAY: return "nedelja";
            default: return "ponedeljak";
        }
    }

}

class Course {
    public int idCourse;
    public String name;
    public int semester;
    public String code;
    public int lecturesPerWeek;
    public int exercisesPerWeek;
    public int labsPerWeek;
    public boolean isOnline;
    public boolean requiresComputerLab;
    public Integer expectedStudents;
    public int parallelGroups = 1;
    public Integer colloquium1Week;
    public Integer colloquium2Week;

    public int getTotalHoursPerWeek() {
        return lecturesPerWeek + exercisesPerWeek + labsPerWeek;
    }

    public boolean requiresSplit() {
        return getTotalHoursPerWeek() > 4;
    }
}

class Professor {
    public int idProfessor;
    public String fullName;
    public String email;
    public boolean isActive;
}

class Room {
    public int idRoom;
    public String code;
    public int capacity;
    public boolean isComputerLab;
    public boolean isActive;
}

class RoomOccupancySlot {
    public int roomId;
    public String day;
    public LocalTime start;
    public LocalTime end;
}

class AcademicEvent {
    public int idAcademicEvent;
    public int idCourse;
    public int idRoom;
    public int idProfessor;
    public String day;
    public LocalTime startTime;
    public LocalTime endTime;
    public String typeEnum;
    public LocalDate date;
    public boolean isOnline;
    public String notes;
    public boolean isPublished;
    public boolean lockedByAdmin;
    public int scheduleId;
    public LocalDateTime startsAt;
    public LocalDateTime endsAt;
}

class Holiday {
    public int idHoliday;
    public String name;
    public LocalDate date;
}

class CoursePriority {
    public Course course;
    public Professor primaryProfessor;
    public Professor secondaryProfessor;
    public double primaryFlexibility = 0.5;
    public double secondaryFlexibility = 0.5;
    public double priority = 0.5;
}

class ScheduleResult {
    public int scheduleId;
    public int successfulCourses;
    public int failedCourses;
    public List<FailedCourse> failedCoursesList;
    public String message;
    public boolean success;
    public long timestamp;

    public ScheduleResult() {
        this.failedCoursesList = new ArrayList<>();
        this.timestamp = System.currentTimeMillis();
    }
}

class FailedCourse {
    public int courseId;
    public String courseName;
    public String reason;
    public int semester;

    public FailedCourse(int courseId, String courseName, String reason, int semester) {
        this.courseId = courseId;
        this.courseName = courseName;
        this.reason = reason;
        this.semester = semester;
    }
}

