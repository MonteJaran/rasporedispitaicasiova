import java.sql.*;
import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.stream.Collectors;

public class ColloquiumService {

    private static final String SE_MAJOR = "Softverski inženjering";
    private static final String ICT_MAJOR = "Informaciono komunikacione tehnologije";

    private static class Course {
        int id;
        String name;
        int semester;
        Integer c1Week;
        Integer c2Week;
        Integer examWeek;
        String major;

        public Course(int id, String name, int semester, Integer c1Week, Integer c2Week, Integer examWeek, String major) {
            this.id = id;
            this.name = name;
            this.semester = semester;
            this.c1Week = c1Week;
            this.c2Week = c2Week;
            this.examWeek = examWeek;
            this.major = major;
        }
    }

    private static class TemplateEvent {
        int courseId;
        String day;
        LocalTime startTime;
        LocalTime endTime;
        Integer roomId;
        boolean isOnline;
        long professorId;
        int scheduleId;
    }

    private static class ProposedColloquium {
        Course course;
        String type; 
        int week;
        TemplateEvent template;
        LocalDate finalDate;

        public ProposedColloquium(Course course, String type, int week, TemplateEvent template) {
            this.course = course;
            this.type = type;
            this.week = week;
            this.template = template;
        }
    }

    private static class AcademicYear {
        LocalDate winterStart;
        LocalDate summerStart;
    }

    public String generateColloquiums() {
        Connection conn = null;
        try {
            conn = BazaInicijalizacija.uspostaviKonekciju();

            if (!isScheduleLocked(conn)) {
                return "Raspored predavanja nije zaključan od strane admina. Nije moguće generisati kolokvijume.";
            }

            AcademicYear year = loadAcademicYear(conn);
            if (year == null) return "GRESKA: Nema aktivne akademske godine.";

            List<Course> courses = loadCourses(conn);
            Map<Integer, TemplateEvent> templates = loadTemplates(conn);

            List<ProposedColloquium> finalProposals = new ArrayList<>();

            Map<Integer, List<Course>> bySemester = courses.stream().collect(Collectors.groupingBy(c -> c.semester));

            for (Map.Entry<Integer, List<Course>> entry : bySemester.entrySet()) {
                int semester = entry.getKey();
                List<Course> semCourses = entry.getValue();
                
                boolean isWinter = Arrays.asList(1, 3, 5).contains(semester);
                boolean isSummer = Arrays.asList(2, 4, 6).contains(semester);
                if (!isWinter && !isSummer) continue; 

                LocalDate semStart = isWinter ? year.winterStart : year.summerStart;
                if (semStart == null) continue;

                List<ProposedColloquium> col1List = new ArrayList<>();
                List<ProposedColloquium> col2List = new ArrayList<>();
                List<ProposedColloquium> examList = new ArrayList<>();

                for (Course c : semCourses) {
                    TemplateEvent t = templates.get(c.id);
                    if (t == null) continue;

                    if (c.c1Week == null) return "Za predmet " + c.name + " nije definisana sedmica za Kolokvijum 1.";
                    if (c.c1Week > 0) col1List.add(new ProposedColloquium(c, "COLLOQUIUM_1", c.c1Week, t));

                    if (c.c2Week == null) return "Za predmet " + c.name + " nije definisana sedmica za Kolokvijum 2.";
                    if (c.c2Week > 0) col2List.add(new ProposedColloquium(c, "COLLOQUIUM_2", c.c2Week, t));

                    if (c.examWeek != null && c.examWeek > 0) examList.add(new ProposedColloquium(c, "EXAM", c.examWeek, t));
                }

                try {
                    processSemester(col1List, col2List, examList, semester);
                } catch (Exception e) {
                    return "GRESKA: " + e.getMessage();
                }

                for (ProposedColloquium p : col1List) {
                    calculateDate(p, semStart);
                    finalProposals.add(p);
                }
                for (ProposedColloquium p : col2List) {
                    calculateDate(p, semStart);
                    finalProposals.add(p);
                }
                for (ProposedColloquium p : examList) {
                    calculateDate(p, semStart);
                    finalProposals.add(p);
                }
            }

            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                deleteOldColloquiums(conn);
                insertNewColloquiums(conn, finalProposals);
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }

            return "OK";

        } catch (Exception e) {
            e.printStackTrace();
            return "GRESKA: " + e.getMessage();
        } finally {
            if (conn != null) try { conn.close(); } catch (SQLException e) {}
        }
    }

    private void processSemester(List<ProposedColloquium> col1, List<ProposedColloquium> col2,
            List<ProposedColloquium> exams, int semester) throws Exception {
        Map<Integer, WeekStatus> schedule = new TreeMap<>();
        placeRound(col1, semester, schedule);
        placeRound(col2, semester, schedule);
        placeRound(exams, semester, schedule);
    }

    private void placeRound(List<ProposedColloquium> proposals, int semester, Map<Integer, WeekStatus> schedule)
            throws Exception {
        if (proposals.isEmpty()) return;

        proposals.sort(Comparator.comparingInt(p -> p.week));

        List<Integer> requested = new ArrayList<>();
        for (ProposedColloquium p : proposals) {
            requested.add(p.week);
        }

        int spread = balancedSpread(proposals, semester);

        Map<Integer, WeekStatus> attempt = copyOf(schedule);
        try {
            fillWeeks(proposals, semester, attempt, spread);
            validateSpan(proposals, semester);
        } catch (Exception balancingFailed) {
            for (int i = 0; i < proposals.size(); i++) {
                proposals.get(i).week = requested.get(i);
            }
            attempt = copyOf(schedule);
            fillWeeks(proposals, semester, attempt, 1);
            validateSpan(proposals, semester);
        }

        schedule.clear();
        schedule.putAll(attempt);
    }

    private void fillWeeks(List<ProposedColloquium> proposals, int semester,
            Map<Integer, WeekStatus> schedule, int spread) throws Exception {
        int capacity = weeklyCapacity(semester);
        boolean majorRules = usesMajorRules(semester);

        for (ProposedColloquium p : proposals) {
            int requested = p.week;
            int limit = requested + spread - 1;
            Integer chosen = leastLoadedWeek(p, requested, limit, schedule, capacity, majorRules);

            while (chosen == null) {
                if (limit > requested + 15) {
                    throw new Exception("Nemoguće rasporediti kolokvijume za semestar " + semester +
                        " (Previše konflikata za predmet " + p.course.name + ")");
                }
                limit++;
                chosen = leastLoadedWeek(p, requested, limit, schedule, capacity, majorRules);
            }

            p.week = chosen;
            occupy(schedule, chosen, p);
        }
    }

    private int balancedSpread(List<ProposedColloquium> proposals, int semester) {
        int needed = (int) Math.ceil(proposals.size() / (double) weeklyCapacity(semester));
        if (usesMajorRules(semester)) {
            needed = Math.max(needed, maxMajorCount(proposals));
        }
        return Math.max(1, needed);
    }

    private Map<Integer, WeekStatus> copyOf(Map<Integer, WeekStatus> schedule) {
        Map<Integer, WeekStatus> copy = new TreeMap<>();
        for (Map.Entry<Integer, WeekStatus> entry : schedule.entrySet()) {
            copy.put(entry.getKey(), new WeekStatus(entry.getValue()));
        }
        return copy;
    }

    private Integer leastLoadedWeek(ProposedColloquium p, int fromWeek, int toWeek,
            Map<Integer, WeekStatus> schedule, int capacity, boolean majorRules) {
        Integer best = null;
        int bestLoad = Integer.MAX_VALUE;
        for (int w = fromWeek; w <= toWeek; w++) {
            WeekStatus status = schedule.get(w);
            if (!fits(p, status, capacity, majorRules)) continue;
            int load = (status == null) ? 0 : status.count;
            if (load < bestLoad) {
                bestLoad = load;
                best = w;
            }
        }
        return best;
    }

    private boolean fits(ProposedColloquium p, WeekStatus status, int capacity, boolean majorRules) {
        if (status == null) return true;

        if (status.count >= capacity) return false;

        if (status.courseIds.contains(p.course.id)) return false;

        if (!majorRules) return true;

        if (p.course.major == null) return !status.hasCommon;

        if (SE_MAJOR.equals(p.course.major)) return !status.hasSE;
        if (ICT_MAJOR.equals(p.course.major)) return !status.hasICT;
        return true;
    }

    private void occupy(Map<Integer, WeekStatus> schedule, int week, ProposedColloquium p) {
        WeekStatus status = schedule.computeIfAbsent(week, k -> new WeekStatus());
        status.count++;
        status.courseIds.add(p.course.id);
        if (p.course.major == null) status.hasCommon = true;
        else if (SE_MAJOR.equals(p.course.major)) status.hasSE = true;
        else if (ICT_MAJOR.equals(p.course.major)) status.hasICT = true;
    }

    private int maxMajorCount(List<ProposedColloquium> proposals) {
        int common = 0, se = 0, ict = 0;
        for (ProposedColloquium p : proposals) {
            if (p.course.major == null) common++;
            else if (SE_MAJOR.equals(p.course.major)) se++;
            else if (ICT_MAJOR.equals(p.course.major)) ict++;
        }
        return Math.max(common, Math.max(se, ict));
    }

    private void validateSpan(List<ProposedColloquium> proposals, int semester) throws Exception {
        if (usesMajorRules(semester)) return;

        Set<Integer> weeksUsed = new HashSet<>();
        for (ProposedColloquium p : proposals) {
            weeksUsed.add(p.week);
        }

        if (weeksUsed.size() > 3) {
            throw new Exception("Kolokvijumi za semestar " + semester + " se rasprostiru na vise od 3 sedmice.");
        }
    }

    private int weeklyCapacity(int semester) {
        return usesMajorRules(semester) ? 3 : 2;
    }

    private boolean usesMajorRules(int semester) {
        return semester == 4 || semester == 5 || semester == 6;
    }

    private static class WeekStatus {
        int count = 0;
        boolean hasCommon = false;
        boolean hasSE = false;
        boolean hasICT = false;
        final Set<Integer> courseIds = new HashSet<>();

        WeekStatus() {
        }

        WeekStatus(WeekStatus other) {
            this.count = other.count;
            this.hasCommon = other.hasCommon;
            this.hasSE = other.hasSE;
            this.hasICT = other.hasICT;
            this.courseIds.addAll(other.courseIds);
        }
    }

    private boolean isScheduleLocked(Connection conn) throws SQLException {
        String query = "SELECT 1 FROM academic_event WHERE locked_by_admin = true LIMIT 1";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            return rs.next();
        }
    }

    private AcademicYear loadAcademicYear(Connection conn) throws SQLException {
        String query = "SELECT winter_semester_start, summer_semester_start FROM academic_year WHERE is_active = TRUE LIMIT 1";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            if (rs.next()) {
                AcademicYear ay = new AcademicYear();
                java.sql.Date winter = rs.getDate("winter_semester_start");
                java.sql.Date summer = rs.getDate("summer_semester_start");
                if (winter != null) ay.winterStart = winter.toLocalDate();
                if (summer != null) ay.summerStart = summer.toLocalDate();
                return ay;
            }
        }
        return null;
    }

    private List<Course> loadCourses(Connection conn) throws SQLException {
        List<Course> list = new ArrayList<>();
        String query = "SELECT id, name, semester, colloquium_1_week, colloquium_2_week, final_exam_week, major FROM course";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            while (rs.next()) {
                Integer c1 = rs.getInt("colloquium_1_week");
                if (rs.wasNull()) c1 = null;
                Integer c2 = rs.getInt("colloquium_2_week");
                if (rs.wasNull()) c2 = null;
                Integer examWeek = rs.getInt("final_exam_week");
                if (rs.wasNull()) examWeek = null;
                String major = rs.getString("major");
                if (rs.wasNull()) major = null;
                list.add(new Course(rs.getInt("id"), rs.getString("name"), rs.getInt("semester"), c1, c2, examWeek, major));
            }
        }
        return list;
    }

    private Map<Integer, TemplateEvent> loadTemplates(Connection conn) throws SQLException {
        Map<Integer, TemplateEvent> map = new HashMap<>();
        String query = "SELECT course_id, day, starts_at, ends_at, room_id, is_online, created_by_professor, schedule_id " +
                       "FROM academic_event " +
                       "WHERE type_enum = 'EXERCISE' AND locked_by_admin = true";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            while (rs.next()) {
                TemplateEvent t = new TemplateEvent();
                t.courseId = rs.getInt("course_id");
                t.day = rs.getString("day");
                int rid = rs.getInt("room_id");
                t.roomId = rs.wasNull() ? null : rid;
                t.isOnline = rs.getBoolean("is_online");
                t.professorId = rs.getLong("created_by_professor");
                t.scheduleId = rs.getInt("schedule_id");
                Timestamp start = rs.getTimestamp("starts_at");
                Timestamp end = rs.getTimestamp("ends_at");
                if (start != null) t.startTime = start.toLocalDateTime().toLocalTime();
                if (end != null) t.endTime = end.toLocalDateTime().toLocalTime();
                map.putIfAbsent(t.courseId, t);
            }
        }
        return map;
    }
    
    private void calculateDate(ProposedColloquium p, LocalDate semesterStart) {
        if (p.week <= 0) return;
        LocalDate startOfWeek1 = semesterStart.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate startOfTargetWeek = startOfWeek1.plusWeeks(p.week - 1);
        
        DayOfWeek dow = parseDayOfWeek(p.template.day);
        
        LocalDate date = startOfTargetWeek;
        while (date.getDayOfWeek() != dow) {
            date = date.plusDays(1);
        }
        p.finalDate = date;
    }

    private DayOfWeek parseDayOfWeek(String day) {
        if (day == null) return DayOfWeek.MONDAY;
        String d = day.toLowerCase();
        if (d.contains("pon")) return DayOfWeek.MONDAY;
        if (d.contains("uto")) return DayOfWeek.TUESDAY;
        if (d.contains("sri") || d.contains("sre")) return DayOfWeek.WEDNESDAY;
        if (d.contains("cet") || d.contains("čet")) return DayOfWeek.THURSDAY;
        if (d.contains("pet")) return DayOfWeek.FRIDAY;
        if (d.contains("sub")) return DayOfWeek.SATURDAY;
        if (d.contains("ned")) return DayOfWeek.SUNDAY;
        return DayOfWeek.MONDAY; 
    }

    private void deleteOldColloquiums(Connection conn) throws SQLException {
        String sql = "DELETE FROM academic_event " +
                "WHERE type_enum IN ('COLLOQUIUM', 'COLLOQUIUM_1', 'COLLOQUIUM_2', 'EXAM') " +
                "AND notes = 'generated'";
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql);
        }
    }

    private void insertNewColloquiums(Connection conn, List<ProposedColloquium> proposals) throws SQLException {
        String sql = "INSERT INTO academic_event " +
                "(course_id, type_enum, starts_at, ends_at, room_id, is_online, created_by_professor, schedule_id, locked_by_admin, notes, day, is_published) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (ProposedColloquium p : proposals) {
                LocalDateTime startDt = LocalDateTime.of(p.finalDate, p.template.startTime);
                LocalDateTime endDt = LocalDateTime.of(p.finalDate, p.template.endTime);

                ps.setInt(1, p.course.id);
                ps.setString(2, p.type);
                ps.setTimestamp(3, Timestamp.valueOf(startDt));
                ps.setTimestamp(4, Timestamp.valueOf(endDt));
                if (p.template.roomId == null) {
                    ps.setNull(5, java.sql.Types.BIGINT);
                } else {
                    ps.setInt(5, p.template.roomId);
                }
                ps.setBoolean(6, p.template.isOnline);
                ps.setLong(7, p.template.professorId);
                ps.setInt(8, p.template.scheduleId);

                ps.setBoolean(9, true);

                ps.setString(10, "generated");
                ps.setString(11, p.template.day);
                ps.setBoolean(12, true);

                ps.addBatch();
            }
            ps.executeBatch();
        }
    }
}
