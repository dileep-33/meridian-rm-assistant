package com.meridian.mcp;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/** In-memory seed data and entitlements. nationalId and dob never leave this service. */
@Component
public class BankData {

    public record Account(String product, String number, BigDecimal balance) {}
    public record Loan(String product, BigDecimal outstanding, String status) {}
    public record Txn(LocalDate date, String type, BigDecimal amount, String description) {}
    public record Customer(String id, String name, Integer bureauScore, String nationalId,
                           String dateOfBirth, String email, String phone,
                           List<Account> accounts, List<Loan> loans, List<Txn> transactions) {}

    private static BigDecimal d(String v) { return new BigDecimal(v); }

    private final Map<String, Set<String>> entitlements = Map.of(
            "rm-37", Set.of("40817", "63092"),
            "rm-58", Set.of("52364"));

    private final Map<String, Customer> customers = Map.of(
            "40817", new Customer("40817", "Neha Sharma", 758, "407-25-8193", "1988-09-23",
                    "neha.sharma@example.com", "+1-628-555-0163",
                    List.of(new Account("CHECKING", "006310007258", d("18365.42")),
                            new Account("SAVINGS", "006310001593", d("72480.35"))),
                    List.of(new Loan("PERSONAL", d("128750.00"), "CURRENT")),
                    List.of(new Txn(LocalDate.parse("2026-11-18"), "DEBIT", d("184.35"), "PHARMACY"),
                            new Txn(LocalDate.parse("2026-11-02"), "CREDIT", d("6450.00"), "PAYROLL"),
                            new Txn(LocalDate.parse("2026-10-21"), "DEBIT", d("132.60"), "UTILITIES"),
                            new Txn(LocalDate.parse("2026-10-07"), "DEBIT", d("1475.00"), "RENT"),
                            new Txn(LocalDate.parse("2026-10-02"), "CREDIT", d("6450.00"), "PAYROLL"),
                            new Txn(LocalDate.parse("2026-09-12"), "DEBIT", d("55.00"), "FEE"))),
            "52364", new Customer("52364", "Arjun Mehta", 672, "518-36-2074", "1982-03-08",
                    "arjun.mehta@example.com", "+1-628-555-0128",
                    List.of(new Account("CHECKING", "006310005806", d("2745.80")),
                            new Account("SAVINGS", "006310002947", d("21300.00"))),
                    List.of(new Loan("AUTO", d("18600.00"), "CURRENT")),
                    List.of(new Txn(LocalDate.parse("2026-11-14"), "DEBIT", d("78.45"), "FUEL"),
                            new Txn(LocalDate.parse("2026-11-02"), "CREDIT", d("4150.00"), "PAYROLL"),
                            new Txn(LocalDate.parse("2026-10-24"), "DEBIT", d("365.00"), "AUTO LOAN"))),
            "63092", new Customer("63092", "Kavya Iyer", 796, "629-47-3581", "1994-12-02",
                    "kavya.iyer@example.com", "+1-628-555-0151",
                    List.of(new Account("CHECKING", "006310008135", d("2365.00")),
                            new Account("SAVINGS", "006310004679", d("138750.00"))),
                    List.of(),
                    List.of(new Txn(LocalDate.parse("2026-11-09"), "DEBIT", d("118.75"), "INSURANCE"),
                            new Txn(LocalDate.parse("2026-10-15"), "DEBIT", d("15.00"), "MONTHLY_FEE"))));

    /** True only if the RM is entitled AND the customer exists. */
    public boolean entitled(String rmId, String customerId) {
        Set<String> ids = entitlements.get(rmId);
        return ids != null && ids.contains(customerId) && customers.containsKey(customerId);
    }

    public Customer customer(String id) { return customers.get(id); }

    public List<Txn> recent(Customer c, int limit) {
        return c.transactions().stream()
                .sorted(Comparator.comparing(Txn::date).reversed())
                .limit(limit).toList();
    }
}
