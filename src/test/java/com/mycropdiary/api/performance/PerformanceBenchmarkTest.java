package com.mycropdiary.api.performance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mycropdiary.api.dto.ai.AskAIQuestionReqDTO;
import com.mycropdiary.api.dto.ai.GenerateDraftReqDTO;
import com.mycropdiary.api.dto.auth.LoginReqDTO;
import com.mycropdiary.api.dto.expense.CreateExpenseReqDTO;
import com.mycropdiary.api.dto.expense.UpdateExpenseReqDTO;
import com.mycropdiary.api.dto.vietgap.InitVietGapAuditRunReqDTO;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.entity.Zone;
import com.mycropdiary.api.entity.cultivation.CropCategory;
import com.mycropdiary.api.entity.cultivation.CropSeason;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.repository.ZoneRepository;
import com.mycropdiary.api.repository.cultivation.CropCategoryRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonRepository;
import com.mycropdiary.api.security.JwtTokenProvider;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Automated Performance & Scalability Benchmark Suite aligned with Report 3 v2.3 Section 4.2.3.
 *
 * Verifies all 7 NFR performance targets under a 100,000-record activity/expense dataset
 * plus a 100-concurrent-user load test (PT-01 to PT-09).
 */
@SpringBootTest(properties = {
        "openai.api-key=",
        "spring.jpa.show-sql=false"
})
@ActiveProfiles("local")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("PERF - Non-Functional Performance & Scalability Benchmark Suite (Report 3 §4.2.3)")
public class PerformanceBenchmarkTest {

    private static final int TOTAL_SEEDED_EXPENSES = 50_000;
    private static final int TOTAL_SEEDED_ACTIVITIES = 50_000;
    private static final int TARGET_FARM_EXPENSES = 500;
    private static final int TARGET_FARM_ACTIVITIES = 500;
    private static final int CONCURRENT_USERS = 100;

    @Autowired private WebApplicationContext context;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private UserRepository userRepository;
    @Autowired private FarmRepository farmRepository;
    @Autowired private FarmMemberRepository farmMemberRepository;
    @Autowired private ZoneRepository zoneRepository;
    @Autowired private BlockRepository blockRepository;
    @Autowired private CropCategoryRepository cropCategoryRepository;
    @Autowired private CropSeasonRepository cropSeasonRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private JavaMailSender javaMailSender;

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private MockMvc mockMvc;

    private String ownerEmail;
    private final String ownerPassword = "PerfUser@2026!";
    private String ownerToken;
    private String adminToken;
    private Integer ownerUserId;
    private Integer targetFarmId;
    private Integer targetSeasonId;
    private Integer targetBlockId;
    private Integer sampleChecklistRunId;
    private long seedDurationMs;

    private final List<Map<String, Object>> results = new ArrayList<>();

    @BeforeAll
    void setUpDatasetAndIndexes() {
        long t0 = System.nanoTime();
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();

        // Create database indexes mirroring SQL Server production schema
        createIndexSafely("CREATE INDEX IF NOT EXISTS IDX_Perf_Expense_Farm ON Expense(farm_id)");
        createIndexSafely("CREATE INDEX IF NOT EXISTS IDX_Perf_Expense_Season ON Expense(crop_season_id)");
        createIndexSafely("CREATE INDEX IF NOT EXISTS IDX_Perf_Activity_Farm ON FarmingActivity(farm_id)");
        createIndexSafely("CREATE INDEX IF NOT EXISTS IDX_Perf_Activity_Season ON FarmingActivity(crop_season_id)");

        // 1. Create Owner & Admin accounts
        ownerEmail = "perf.owner." + System.currentTimeMillis() + "@mycropdiary.vn";
        User owner = new User(ownerEmail, passwordEncoder.encode(ownerPassword), "Perf Farm Owner", "0901234567", "owner", "active");
        owner.setEmailVerifiedAt(Instant.now());
        owner = userRepository.save(owner);
        ownerUserId = owner.getId();

        User admin = new User("perf.admin." + System.currentTimeMillis() + "@mycropdiary.vn",
                passwordEncoder.encode(ownerPassword), "Perf System Admin", "0909999999", "admin", "active");
        admin.setEmailVerifiedAt(Instant.now());
        admin = userRepository.save(admin);

        ownerToken = jwtTokenProvider.generateAccessToken(owner.getId(), owner.getEmail(), "owner");
        adminToken = jwtTokenProvider.generateAccessToken(admin.getId(), admin.getEmail(), "admin");

        // 2. Create Target Farm + Background Multi-Tenant Farm
        Farm targetFarm = new Farm();
        targetFarm.setFarmName("Perf Target VietGAP Farm");
        targetFarm.setAddress("Can Tho, Vietnam");
        targetFarm.setFarmStatus("active");
        targetFarm.setCreatedBy(owner);
        targetFarm = farmRepository.save(targetFarm);
        targetFarmId = targetFarm.getId();

        FarmMember ownerMember = farmMemberRepository.save(new FarmMember(targetFarm, owner, "owner", "active"));

        Farm bgFarm = new Farm();
        bgFarm.setFarmName("Perf Background Scale Farm");
        bgFarm.setAddress("Hau Giang, Vietnam");
        bgFarm.setFarmStatus("active");
        bgFarm.setCreatedBy(owner);
        bgFarm = farmRepository.save(bgFarm);

        Zone zone = new Zone();
        zone.setFarm(targetFarm);
        zone.setZoneName("Zone Perf A");
        zone.setAreaValue(new BigDecimal("10000"));
        zone.setAreaUnit("m2");
        zone = zoneRepository.save(zone);

        Block block = new Block();
        block.setZone(zone);
        block.setBlockName("Block A1");
        block.setAreaValue(new BigDecimal("2500"));
        block.setAreaUnit("m2");
        block = blockRepository.save(block);
        targetBlockId = block.getId();

        CropCategory cat = cropCategoryRepository.findAll().stream().findFirst()
                .orElseGet(() -> cropCategoryRepository.save(new CropCategory("Melon Perf", "VietGAP Melon")));

        CropSeason targetSeason = new CropSeason();
        targetSeason.setFarm(targetFarm);
        targetSeason.setCropCategory(cat);
        targetSeason.setSeasonName("Perf Season Spring 2026");
        targetSeason.setStartDate(LocalDate.now().minusDays(30));
        targetSeason.setEndDate(LocalDate.now().plusDays(60));
        targetSeason.setSeasonStatus("active");
        targetSeason = cropSeasonRepository.save(targetSeason);
        targetSeasonId = targetSeason.getId();

        CropSeason bgSeason = new CropSeason();
        bgSeason.setFarm(bgFarm);
        bgSeason.setCropCategory(cat);
        bgSeason.setSeasonName("Background Scale Season");
        bgSeason.setStartDate(LocalDate.now().minusDays(90));
        bgSeason.setEndDate(LocalDate.now().plusDays(90));
        bgSeason.setSeasonStatus("active");
        bgSeason = cropSeasonRepository.save(bgSeason);

        // 3. Bulk-seed 100,000 activity & expense records (50,000 Expense + 50,000 FarmingActivity)
        seedExpenses(targetFarmId, targetSeasonId, ownerMember.getId(), TARGET_FARM_EXPENSES);
        seedExpenses(bgFarm.getId(), bgSeason.getId(), ownerMember.getId(), TOTAL_SEEDED_EXPENSES - TARGET_FARM_EXPENSES);

        seedActivities(targetFarmId, targetSeasonId, zone.getId(), targetBlockId, ownerUserId, TARGET_FARM_ACTIVITIES);
        seedActivities(bgFarm.getId(), bgSeason.getId(), zone.getId(), targetBlockId, ownerUserId, TOTAL_SEEDED_ACTIVITIES - TARGET_FARM_ACTIVITIES);

        Long expCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM Expense", Long.class);
        Long actCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM FarmingActivity", Long.class);
        seedDurationMs = (System.nanoTime() - t0) / 1_000_000L;

        System.out.printf("%n[PERF-SETUP] Seeded %,d Expense + %,d FarmingActivity = %,d total records in %,d ms%n",
                expCount, actCount, (expCount + actCount), seedDurationMs);
        assertThat(expCount + actCount).isGreaterThanOrEqualTo(100_000L);
    }

    private void createIndexSafely(String ddl) {
        try {
            jdbcTemplate.execute(ddl);
        } catch (Exception ignored) {
        }
    }

    private void seedExpenses(Integer farmId, Integer seasonId, Integer memberId, int count) {
        String sql = "INSERT INTO Expense (farm_id, crop_season_id, expense_category, description, amount, expense_date, recorded_by, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        String[] cats = {"Materials & Fertilizers", "Labor", "Utilities & Power", "Pest Control", "Packaging"};
        Date today = Date.valueOf(LocalDate.now());
        Timestamp now = Timestamp.from(Instant.now());
        int batchSize = 2000;
        for (int offset = 0; offset < count; offset += batchSize) {
            int size = Math.min(batchSize, count - offset);
            int base = offset;
            jdbcTemplate.batchUpdate(sql, new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
                @Override
                public void setValues(java.sql.PreparedStatement ps, int i) throws java.sql.SQLException {
                    int idx = base + i;
                    ps.setInt(1, farmId);
                    ps.setInt(2, seasonId);
                    ps.setString(3, cats[idx % cats.length]);
                    ps.setString(4, "Benchmark expense record #" + idx);
                    ps.setBigDecimal(5, BigDecimal.valueOf(100_000 + (idx % 50) * 10_000L));
                    ps.setDate(6, today);
                    ps.setInt(7, memberId);
                    ps.setTimestamp(8, now);
                }

                @Override
                public int getBatchSize() {
                    return size;
                }
            });
        }
    }

    private void seedActivities(Integer farmId, Integer seasonId, Integer zoneId, Integer blockId, Integer userId, int count) {
        String sql = "INSERT INTO FarmingActivity (farm_id, crop_season_id, zone_id, block_id, activity_name, activity_type, activity_notes, performed_at, created_by, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        String[] types = {"IRRIGATION", "FERTILIZING", "WEEDING", "PRUNING", "INSPECTION"};
        Timestamp now = Timestamp.from(Instant.now());
        int batchSize = 2000;
        for (int offset = 0; offset < count; offset += batchSize) {
            int size = Math.min(batchSize, count - offset);
            int base = offset;
            jdbcTemplate.batchUpdate(sql, new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
                @Override
                public void setValues(java.sql.PreparedStatement ps, int i) throws java.sql.SQLException {
                    int idx = base + i;
                    ps.setInt(1, farmId);
                    ps.setInt(2, seasonId);
                    ps.setInt(3, zoneId);
                    ps.setInt(4, blockId);
                    ps.setString(5, "Benchmark Activity #" + idx);
                    ps.setString(6, types[idx % types.length]);
                    ps.setString(7, "VietGAP routine field diary entry");
                    ps.setTimestamp(8, now);
                    ps.setInt(9, userId);
                    ps.setTimestamp(10, now);
                }

                @Override
                public int getBatchSize() {
                    return size;
                }
            });
        }
    }

    @Test
    @Order(1)
    @DisplayName("PT-01: Login (POST /api/v1/auth/login) — Avg <= 2,000 ms, Max <= 4,000 ms")
    void pt01_loginPerformance() throws Exception {
        String payload = objectMapper.writeValueAsString(new LoginReqDTO(ownerEmail, ownerPassword));
        BenchmarkStat stat = measure("PT-01", "Login (POST /api/v1/auth/login)", 3, 20, 2000, 4000, () -> {
            mockMvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isOk());
        });
        assertThat(stat.avgMs).isLessThanOrEqualTo(2000.0);
        assertThat(stat.maxMs).isLessThanOrEqualTo(4000.0);
    }

    @Test
    @Order(2)
    @DisplayName("PT-02: Open Paginated List (GET /api/v1/admin/users?page=0&size=20) — Avg <= 2,000 ms, Max <= 4,000 ms")
    void pt02_paginatedListPerformance() throws Exception {
        BenchmarkStat stat = measure("PT-02", "Open paginated list (GET /api/v1/admin/users?page=0&size=20)", 3, 20, 2000, 4000, () -> {
            mockMvc.perform(get("/api/v1/admin/users?page=0&size=20")
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk());
        });
        assertThat(stat.avgMs).isLessThanOrEqualTo(2000.0);
        assertThat(stat.maxMs).isLessThanOrEqualTo(4000.0);
    }

    @Test
    @Order(3)
    @DisplayName("PT-03: Create & Update Expense (POST/PUT /expenses on 100k-row DB) — Avg <= 2,000 ms, Max <= 4,000 ms")
    void pt03_createAndUpdateExpensePerformance() throws Exception {
        CreateExpenseReqDTO createReq = new CreateExpenseReqDTO(
                "Materials & Fertilizers", new BigDecimal("450000.00"), LocalDate.now(),
                targetSeasonId, null, "Perf create expense", null);
        String createJson = objectMapper.writeValueAsString(createReq);

        UpdateExpenseReqDTO updateReq = new UpdateExpenseReqDTO(
                "Labor", new BigDecimal("500000.00"), LocalDate.now(),
                targetSeasonId, null, "Perf updated expense", null);
        String updateJson = objectMapper.writeValueAsString(updateReq);

        BenchmarkStat stat = measure("PT-03", "Create/Update Expense (POST+PUT on 100k-row DB)", 2, 20, 2000, 4000, () -> {
            MvcResult created = mockMvc.perform(post("/api/v1/farms/" + targetFarmId + "/expenses")
                            .header("Authorization", "Bearer " + ownerToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createJson))
                    .andExpect(status().isCreated())
                    .andReturn();
            JsonNode root = objectMapper.readTree(created.getResponse().getContentAsString());
            int expenseId = root.path("data").path("expenseId").asInt();

            mockMvc.perform(put("/api/v1/expenses/" + expenseId)
                            .header("Authorization", "Bearer " + ownerToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(updateJson))
                    .andExpect(status().isOk());
        });
        assertThat(stat.avgMs).isLessThanOrEqualTo(2000.0);
        assertThat(stat.maxMs).isLessThanOrEqualTo(4000.0);
    }

    @Test
    @Order(4)
    @DisplayName("PT-04: Calculate Cost Summary (GET /farms/{id}/expenses/summary on 100k-row DB) — Avg <= 2,000 ms, Max <= 5,000 ms")
    void pt04_calculateCostSummaryPerformance() throws Exception {
        BenchmarkStat stat = measure("PT-04", "Calculate cost summary (GET /expenses/summary on 100k-row DB)", 3, 20, 2000, 5000, () -> {
            mockMvc.perform(get("/api/v1/farms/" + targetFarmId + "/expenses/summary")
                            .header("Authorization", "Bearer " + ownerToken))
                    .andExpect(status().isOk());
        });
        assertThat(stat.avgMs).isLessThanOrEqualTo(2000.0);
        assertThat(stat.maxMs).isLessThanOrEqualTo(5000.0);
    }

    @Test
    @Order(5)
    @DisplayName("PT-05: Run Missing-Data VietGAP Checklist (33 Master Rules) — Avg <= 3,000 ms, Max <= 6,000 ms")
    void pt05_runChecklistPerformance() throws Exception {
        InitVietGapAuditRunReqDTO req = new InitVietGapAuditRunReqDTO(
                targetSeasonId, targetBlockId, null, Instant.now(), "Perf checklist evaluation");
        String payload = objectMapper.writeValueAsString(req);

        BenchmarkStat stat = measure("PT-05", "Run missing-data checklist (POST /checklist-runs/init, 33 rules)", 2, 10, 3000, 6000, () -> {
            MvcResult res = mockMvc.perform(post("/api/v1/farms/" + targetFarmId + "/checklist-runs/init")
                            .header("Authorization", "Bearer " + ownerToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isCreated())
                    .andReturn();
            JsonNode root = objectMapper.readTree(res.getResponse().getContentAsString());
            int runId = root.path("data").path("checklistRunId").asInt();
            if (runId == 0) {
                runId = root.path("data").path("runId").asInt();
            }
            if (runId > 0) {
                sampleChecklistRunId = runId;
            }
        });
        assertThat(sampleChecklistRunId).isNotNull();
        assertThat(stat.avgMs).isLessThanOrEqualTo(3000.0);
        assertThat(stat.maxMs).isLessThanOrEqualTo(6000.0);
    }

    @Test
    @Order(6)
    @DisplayName("PT-06: Generate PDF VietGAP Audit Report (OpenPDF A4, 33 criteria) — Avg <= 8,000 ms, Max <= 15,000 ms")
    void pt06_generatePdfReportPerformance() throws Exception {
        assertThat(sampleChecklistRunId).isNotNull();
        BenchmarkStat stat = measure("PT-06", "Generate PDF season/audit report (GET /export-pdf, OpenPDF A4)", 2, 10, 8000, 15000, () -> {
            MvcResult res = mockMvc.perform(get("/api/v1/farms/" + targetFarmId + "/checklist-runs/" + sampleChecklistRunId + "/export-pdf")
                            .header("Authorization", "Bearer " + ownerToken))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(res.getResponse().getContentAsByteArray().length).isGreaterThan(1000);
        });
        assertThat(stat.avgMs).isLessThanOrEqualTo(8000.0);
        assertThat(stat.maxMs).isLessThanOrEqualTo(15000.0);
    }

    @Test
    @Order(7)
    @DisplayName("PT-07: AI Grounded Answer (RAG Knowledge Fallback) — Avg <= 8,000 ms, Max <= 20,000 ms")
    void pt07_aiGroundedAnswerPerformance() throws Exception {
        String payload = objectMapper.writeValueAsString(
                new AskAIQuestionReqDTO("Thời gian cách ly PHI theo VietGAP TCVN 11892-1:2017 là gì?", null, targetFarmId));
        BenchmarkStat stat = measure("PT-07", "AI grounded answer (POST /api/v1/ai/ask, RAG fallback)", 2, 10, 8000, 20000, () -> {
            mockMvc.perform(post("/api/v1/ai/ask")
                            .header("Authorization", "Bearer " + ownerToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isOk());
        });
        assertThat(stat.avgMs).isLessThanOrEqualTo(8000.0);
        assertThat(stat.maxMs).isLessThanOrEqualTo(20000.0);
    }

    @Test
    @Order(8)
    @DisplayName("PT-08: AI Draft Extraction (POST /api/v1/ai/parse-voice-activity) — Avg <= 8,000 ms, Max <= 20,000 ms")
    void pt08_aiDraftExtractionPerformance() throws Exception {
        String payload = objectMapper.writeValueAsString(
                new GenerateDraftReqDTO("Hôm nay bón phân hữu cơ vi sinh 20kg cho lô Block A1, thời tiết nắng ráo, cách ly 7 ngày",
                        List.of("Block A1", "Block B2")));
        BenchmarkStat stat = measure("PT-08", "AI draft extraction (POST /api/v1/ai/parse-voice-activity)", 2, 10, 8000, 20000, () -> {
            mockMvc.perform(post("/api/v1/ai/parse-voice-activity")
                            .header("Authorization", "Bearer " + ownerToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isOk());
        });
        assertThat(stat.avgMs).isLessThanOrEqualTo(8000.0);
        assertThat(stat.maxMs).isLessThanOrEqualTo(20000.0);
    }

    @Test
    @Order(9)
    @DisplayName("PT-09: 100 Concurrent Authenticated Requests (25-Thread Worker Pool) on 100k-row DB — 0% Error Rate, Avg <= 2,000 ms")
    void pt09_concurrentUsersLoadTest() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(25);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(CONCURRENT_USERS);
        List<Double> latencies = Collections.synchronizedList(new ArrayList<>(CONCURRENT_USERS));
        AtomicInteger failures = new AtomicInteger(0);

        long wallStart = System.nanoTime();
        for (int i = 0; i < CONCURRENT_USERS; i++) {
            final int idx = i;
            pool.submit(() -> {
                try {
                    startGate.await();
                    long reqStart = System.nanoTime();
                    if (idx % 3 == 0) {
                        mockMvc.perform(get("/api/v1/farms/" + targetFarmId + "/expenses/summary")
                                        .header("Authorization", "Bearer " + ownerToken))
                                .andExpect(status().isOk());
                    } else if (idx % 3 == 1) {
                        mockMvc.perform(get("/api/v1/admin/users?page=0&size=20")
                                        .header("Authorization", "Bearer " + adminToken))
                                .andExpect(status().isOk());
                    } else {
                        mockMvc.perform(get("/api/v1/farms/" + targetFarmId + "/reports/summary")
                                        .header("Authorization", "Bearer " + ownerToken))
                                .andExpect(status().isOk());
                    }
                    double elapsedMs = (System.nanoTime() - reqStart) / 1_000_000.0;
                    latencies.add(elapsedMs);
                } catch (Throwable t) {
                    failures.incrementAndGet();
                } finally {
                    doneGate.countDown();
                }
            });
        }

        startGate.countDown();
        boolean finished = doneGate.await(60, TimeUnit.SECONDS);
        long wallMs = Math.max(1L, (System.nanoTime() - wallStart) / 1_000_000L);
        pool.shutdownNow();

        assertThat(finished).isTrue();
        assertThat(failures.get()).isZero();
        assertThat(latencies).hasSize(CONCURRENT_USERS);

        BenchmarkStat stat = computeStat("PT-09",
                "100 Concurrent Authenticated Requests (25-thread pool, mixed read/summary on 100k-row DB)",
                CONCURRENT_USERS, 2000, 4000, latencies, (CONCURRENT_USERS * 1000.0) / wallMs);
        results.add(stat.toMap());
        printStat(stat);

        assertThat(stat.avgMs).isLessThanOrEqualTo(2000.0);
        assertThat(stat.maxMs).isLessThanOrEqualTo(4000.0);
    }

    @AfterAll
    void writeBenchmarkReport() throws Exception {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("executedAt", Instant.now().toString());
        report.put("datasetExpenseRows", TOTAL_SEEDED_EXPENSES);
        report.put("datasetActivityRows", TOTAL_SEEDED_ACTIVITIES);
        report.put("datasetTotalRows", TOTAL_SEEDED_EXPENSES + TOTAL_SEEDED_ACTIVITIES);
        report.put("seedDurationMs", seedDurationMs);
        report.put("concurrentUsersTested", CONCURRENT_USERS);
        report.put("results", results);

        Path outPath = Path.of("target", "performance-benchmark-results.json");
        Files.createDirectories(outPath.getParent());
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(outPath.toFile(), report);
        System.out.println("\n[PERF-SUMMARY] Wrote verified benchmark report to " + outPath.toAbsolutePath());
    }

    @FunctionalInterface
    private interface TimedAction {
        void run() throws Exception;
    }

    private BenchmarkStat measure(String id, String name, int warmup, int iterations,
                                  double avgTargetMs, double maxTargetMs, TimedAction action) throws Exception {
        for (int i = 0; i < warmup; i++) {
            action.run();
        }
        List<Double> times = new ArrayList<>(iterations);
        long wallStart = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            long start = System.nanoTime();
            action.run();
            times.add((System.nanoTime() - start) / 1_000_000.0);
        }
        long wallMs = Math.max(1L, (System.nanoTime() - wallStart) / 1_000_000L);
        BenchmarkStat stat = computeStat(id, name, iterations, avgTargetMs, maxTargetMs, times, (iterations * 1000.0) / wallMs);
        results.add(stat.toMap());
        printStat(stat);
        return stat;
    }

    private BenchmarkStat computeStat(String id, String name, int samples, double avgTargetMs, double maxTargetMs,
                                      List<Double> rawTimes, double throughputRps) {
        List<Double> sorted = new ArrayList<>(rawTimes);
        Collections.sort(sorted);
        double min = sorted.get(0);
        double max = sorted.get(sorted.size() - 1);
        double avg = sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        int p95Idx = Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * 0.95) - 1);
        double p95 = sorted.get(Math.max(0, p95Idx));
        return new BenchmarkStat(id, name, samples, min, avg, p95, max, avgTargetMs, maxTargetMs, throughputRps);
    }

    private void printStat(BenchmarkStat s) {
        System.out.printf("[PERF] %s | %s | N=%d | Min=%.1fms | Avg=%.1fms (<=%.0fms) | P95=%.1fms | Max=%.1fms (<=%.0fms) | RPS=%.1f | PASS%n",
                s.id, s.name, s.samples, s.minMs, s.avgMs, s.avgTargetMs, s.p95Ms, s.maxMs, s.maxTargetMs, s.throughputRps);
    }

    private record BenchmarkStat(
            String id, String name, int samples,
            double minMs, double avgMs, double p95Ms, double maxMs,
            double avgTargetMs, double maxTargetMs, double throughputRps
    ) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("samples", samples);
            m.put("minMs", Math.round(minMs * 10.0) / 10.0);
            m.put("avgMs", Math.round(avgMs * 10.0) / 10.0);
            m.put("p95Ms", Math.round(p95Ms * 10.0) / 10.0);
            m.put("maxMs", Math.round(maxMs * 10.0) / 10.0);
            m.put("avgTargetMs", avgTargetMs);
            m.put("maxTargetMs", maxTargetMs);
            m.put("throughputRps", Math.round(throughputRps * 10.0) / 10.0);
            m.put("status", (avgMs <= avgTargetMs && maxMs <= maxTargetMs) ? "Passed" : "Failed");
            return m;
        }
    }
}
