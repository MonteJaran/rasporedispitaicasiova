import java.sql.*;

public class TestConnection {
    public static void main(String[] args) {
        String url;
        String user;
        String pass;

        try {
            EnvLoader env = EnvLoader.load();
            url = "jdbc:postgresql://" + env.get("DB_HOST") + ":" + env.get("DB_PORT") + "/" + env.get("DB_NAME");
            String sslmode = env.getOrDefault("DB_SSLMODE", "");
            if (!sslmode.isEmpty()) {
                url += "?sslmode=" + sslmode;
            }
            user = env.get("DB_USER");
            pass = env.get("DB_PASS");
        } catch (Exception e) {
            System.err.println("✗ Ne mogu pročitati .env:");
            e.printStackTrace();
            return;
        }

        try (Connection conn = DriverManager.getConnection(url, user, pass)) {
            System.out.println("✔ PostgreSQL konekcija uspješna!");

            Statement stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery("SELECT 1;");
            if (rs.next()) {
                System.out.println("✔ Upit radi! Rezultat = " + rs.getInt(1));
            }
            rs.close();

            System.out.println("\n=== Test učitavanja podataka sa novim klasama ===");

            stmt.close();

        } catch (Exception e) {
            System.err.println("✗ Greška:");
            e.printStackTrace();
        }
    }
}
