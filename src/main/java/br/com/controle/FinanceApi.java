package br.com.controle;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class FinanceApi {
    private static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    private static final int MAX_CARDS = 6;
    private static final String FIRST_CARD = "Cartão principal";
    private static final Set<String> CATEGORIES = Set.of("Água", "Alimentação", "Assinaturas",
        "Condomínio", "Cuidados pessoais", "Dívida", "Educação", "Energia", "Entretenimento",
        "Estilo de vida", "Farmácia", "Impostos e taxas", "Internet", "Investimento", "Jogos",
        "Lazer", "Moradia", "Pets", "Plano de saúde", "Presentes e doações", "Saúde",
        "Suplementos", "Trabalho", "Transporte", "Vestuário", "Outros");
    private static final RowMapper<CardInfo> CARD = (rs, row) -> new CardInfo(rs.getLong(1), rs.getString(2),
        rs.getInt(3), rs.getInt(4), rs.getBigDecimal(5));
    private final JdbcTemplate db;
    private final AuthRateLimit authRateLimit;
    private final RegistrationPolicy registration;
    private final String dummyHash = Passwords.hash(UUID.randomUUID().toString());

    public FinanceApi(JdbcTemplate db, AuthRateLimit authRateLimit, RegistrationPolicy registration) {
        this.db = db;
        this.authRateLimit = authRateLimit;
        this.registration = registration;
    }

    record Credentials(String identifier, String password, String name, String inviteCode) {}
    record Account(long id, String hash) {}
    record CardInfo(long id, String name, int closeDay, int dueDay, BigDecimal initialBalance) {}
    record CardInput(String name, Integer closeDay, Integer dueDay, BigDecimal initialBalance) {}
    record Entry(Long id, long cardId, String kind, String description, BigDecimal amount, String category,
                 String method, LocalDate day, Integer installmentNumber, Integer installmentCount,
                 BigDecimal purchaseAmount, LocalDate reportDay, boolean locked) {}
    record EntryInput(Long id, Long cardId, String kind, String description, BigDecimal amount, String category,
                      String method, LocalDate day, Integer installments) {}
    record CardSettings(Integer closeDay, Integer dueDay) {}
    record Cycle(LocalDate closesOn, LocalDate dueOn) {}
    record ExistingEntry(long cardId, UUID group, LocalDate day, YearMonth firstPeriod) {}
    record Payment(LocalDate period, LocalDate paidOn, BigDecimal amount) {}
    record Balance(BigDecimal amount) {}
    record Dashboard(String name, LocalDate today, String month, long cardId, List<CardInfo> cards,
                     BigDecimal initialBalance, BigDecimal balance, BigDecimal invoice, LocalDate dueDate,
                     LocalDate closesOn, CardSettings card, Payment payment, List<Entry> entries) {}
    record CardSummary(long id, String name, BigDecimal balance, BigDecimal income, BigDecimal expenses,
                       BigDecimal invoice, LocalDate dueDate, boolean paid) {}
    record Report(String month, List<CardSummary> cards, List<Entry> entries) {}

    @GetMapping("/session")
    Map<String, Object> session(HttpSession session) {
        return Map.of("csrf", token(session), "signedIn", session.getAttribute("owner") != null,
            "today", today(), "inviteOnly", registration.inviteOnly());
    }

    @PostMapping("/register")
    Map<String, String> register(@RequestBody Credentials input, HttpServletRequest request) {
        HttpSession anonymousSession = verify(request);
        if (!registration.inviteOnly()) authRateLimit.register(request.getRemoteAddr());
        String identifier = normalize(input.identifier());
        registration.check(identifier, input.inviteCode());
        if (registration.inviteOnly()) authRateLimit.register(registration.loginBucket(identifier, request.getRemoteAddr()));
        String name = input.name() == null ? "" : input.name().strip();
        require(!name.isEmpty() && name.length() <= 80, "Informe um nome de até 80 caracteres.");
        require(validPassword(input.password()), "Use uma senha de 8 a 128 caracteres.");
        boolean email = identifier.contains("@");
        try {
            // Perfil e primeiro cartão nascem na mesma instrução, sem depender de uma transação externa.
            Long id = db.queryForObject("""
                with profile as (
                    insert into profiles(name,email,phone,password_hash) values (?,?,?,?) returning id
                ), first_card as (
                    insert into cards(owner_id,name) select id,? from profile
                )
                select id from profile
                """, Long.class, name, email ? identifier : null, email ? null : identifier,
                Passwords.hash(input.password()), FIRST_CARD);
            return signIn(request, anonymousSession, id);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Este e-mail ou celular já está cadastrado.");
        }
    }

    @PostMapping("/login")
    Map<String, String> login(@RequestBody Credentials input, HttpServletRequest request) {
        HttpSession anonymousSession = verify(request);
        String identifier = normalize(input.identifier());
        authRateLimit.login(registration.loginBucket(identifier, request.getRemoteAddr()));
        require(validPassword(input.password()), "Confira o e-mail, celular e senha.");
        var accounts = db.query("""
            select id,password_hash from profiles where email=? or phone=?
            """, (rs, row) -> new Account(rs.getLong(1), rs.getString(2)),
            identifier, identifier);
        Account account = accounts.isEmpty() || !registration.allowsLogin(identifier) ? null : accounts.getFirst();
        if (!Passwords.matches(input.password(), account == null ? dummyHash : account.hash()) || account == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "E-mail, celular ou senha incorretos.");
        }
        return signIn(request, anonymousSession, account.id());
    }

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail requestError(ResponseStatusException error) {
        return error.getBody();
    }

    @PostMapping("/logout")
    void logout(HttpServletRequest request) {
        endSession(verify(request));
    }

    @GetMapping("/dashboard")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Dashboard dashboard(@RequestParam String month, @RequestParam(required = false) Long card, HttpSession session) {
        long owner = owner(session);
        YearMonth period = parseMonth(month);
        CardInfo selected = card(owner, card);
        String name = db.queryForObject("select name from profiles where id=?", String.class, owner);
        var payments = db.query("""
            select period,paid_on,amount from invoice_payments where owner_id=? and card_id=? and period=?
            """, (rs, row) -> new Payment(rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class),
                rs.getBigDecimal(3)), owner, selected.id(), period.atDay(1));
        Cycle cycle = cycle(owner, selected, period);
        return new Dashboard(name, today(), period.toString(), selected.id(), cards(owner),
            selected.initialBalance(), balance(owner, selected), invoice(owner, selected.id(), period),
            cycle.dueOn(), cycle.closesOn(), new CardSettings(selected.closeDay(), selected.dueDay()),
            payments.isEmpty() ? null : payments.getFirst(), entries(owner, List.of(selected.id()), period));
    }

    @GetMapping("/report")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Report report(@RequestParam String month, @RequestParam(required = false) List<Long> cards, HttpSession session) {
        long owner = owner(session);
        YearMonth period = parseMonth(month);
        List<CardInfo> available = cards(owner);
        List<CardInfo> selected = available;
        if (cards != null && !cards.isEmpty()) {
            Set<Long> wanted = new LinkedHashSet<>(cards);
            require(wanted.size() <= MAX_CARDS, "Selecione até 6 cartões.");
            selected = available.stream().filter(card -> wanted.contains(card.id())).toList();
            if (selected.size() != wanted.size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Cartão indisponível.");
            }
        }
        List<Entry> entries = entries(owner, selected.stream().map(CardInfo::id).toList(), period);
        List<CardSummary> summaries = new ArrayList<>();
        for (CardInfo card : selected) {
            List<Entry> own = entries.stream().filter(entry -> entry.cardId() == card.id()).toList();
            Boolean paid = db.queryForObject("""
                select exists(select 1 from invoice_payments where owner_id=? and card_id=? and period=?)
                """, Boolean.class, owner, card.id(), period.atDay(1));
            summaries.add(new CardSummary(card.id(), card.name(), balance(owner, card), total(own, "INCOME"),
                total(own, "EXPENSE"), invoice(owner, card.id(), period), cycle(owner, card, period).dueOn(),
                Boolean.TRUE.equals(paid)));
        }
        return new Report(period.toString(), summaries, entries);
    }

    @PostMapping("/cards")
    @Transactional
    Map<String, Long> createCard(@RequestBody CardInput input, HttpServletRequest request) {
        long owner = writeOwner(request);
        lockOwner(owner);
        CardInput card = validCard(input, new CardInput(null, 31, 10, BigDecimal.ZERO));
        Integer count = db.queryForObject("select count(*) from cards where owner_id=?", Integer.class, owner);
        require(count != null && count < MAX_CARDS, "Cada conta pode ter até 6 cartões.");
        try {
            Long id = db.queryForObject("""
                insert into cards(owner_id,name,initial_balance,close_day,due_day) values (?,?,?,?,?) returning id
                """, Long.class, owner, card.name(), card.initialBalance(), card.closeDay(), card.dueDay());
            return Map.of("id", id);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Já existe um cartão com esse nome.");
        }
    }

    @PostMapping("/cards/{id}")
    @Transactional
    void updateCard(@PathVariable long id, @RequestBody CardInput input, HttpServletRequest request) {
        long owner = writeOwner(request);
        lockOwner(owner);
        CardInfo current = card(owner, id);
        CardInput card = validCard(input, new CardInput(current.name(), current.closeDay(), current.dueDay(),
            current.initialBalance()));
        try {
            db.update("""
                update cards set name=?,initial_balance=?,close_day=?,due_day=? where id=? and owner_id=?
                """, card.name(), card.initialBalance(), card.closeDay(), card.dueDay(), id, owner);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Já existe um cartão com esse nome.");
        }
    }

    @DeleteMapping("/cards/{id}")
    @Transactional
    void deleteCard(@PathVariable long id, HttpServletRequest request) {
        long owner = writeOwner(request);
        lockOwner(owner);
        card(owner, id);
        Integer count = db.queryForObject("select count(*) from cards where owner_id=?", Integer.class, owner);
        require(count != null && count > 1, "Mantenha pelo menos um cartão.");
        Boolean used = db.queryForObject("""
            select exists(select 1 from entries where owner_id=? and card_id=?)
                or exists(select 1 from invoice_payments where owner_id=? and card_id=?)
            """, Boolean.class, owner, id, owner, id);
        require(!Boolean.TRUE.equals(used), "Exclua os lançamentos deste cartão antes de removê-lo.");
        db.update("delete from cards where id=? and owner_id=?", id, owner);
    }

    @PostMapping("/balance")
    void balance(@RequestBody Balance value, @RequestParam(required = false) Long card, HttpServletRequest request) {
        long owner = writeOwner(request);
        validateAmount(value.amount(), true);
        long id = card(owner, card).id();
        db.update("update cards set initial_balance=? where id=? and owner_id=?", value.amount(), id, owner);
    }

    @PostMapping("/card")
    @Transactional
    void configureCard(@RequestBody CardSettings settings, @RequestParam(required = false) Long card,
                       HttpServletRequest request) {
        long owner = writeOwner(request);
        require(validCardDay(settings.closeDay()) && validCardDay(settings.dueDay()), "Informe dias entre 1 e 31.");
        lockOwner(owner);
        long id = card(owner, card).id();
        db.update("update cards set close_day=?,due_day=? where id=? and owner_id=?",
            settings.closeDay(), settings.dueDay(), id, owner);
    }

    @GetMapping("/card/preview")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, String> previewCard(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day,
                                    @RequestParam(required = false) Long id,
                                    @RequestParam(required = false) Long card,
                                    HttpSession session) {
        long owner = owner(session);
        require(day.getYear() >= 2000 && !day.isAfter(today()), "Informe uma data válida até hoje.");
        CardInfo selected = card(owner, card);
        ExistingEntry existing = id == null ? null : ensureEditable(owner, id);
        return Map.of("month", purchasePeriod(owner, selected, day, existing).toString());
    }

    @PostMapping("/entries")
    @Transactional
    Map<String, String> save(@RequestBody EntryInput entry, HttpServletRequest request) {
        long owner = writeOwner(request);
        lockOwner(owner);
        require(entry.kind() != null && Set.of("EXPENSE", "INCOME").contains(entry.kind()), "Tipo inválido.");
        require(entry.method() != null && Set.of("CREDIT", "DEBIT", "PIX", "CASH", "BOLETO").contains(entry.method()),
            "Meio de pagamento inválido.");
        require(entry.category() != null && CATEGORIES.contains(entry.category()), "Categoria inválida.");
        require(entry.description() != null && !entry.description().isBlank() && entry.description().length() <= 120,
            "Informe uma descrição de até 120 caracteres.");
        require(entry.day() != null && entry.day().getYear() >= 2000 && !entry.day().isAfter(today()),
            "Informe uma data válida até hoje.");
        boolean credit = "CREDIT".equals(entry.method());
        require(!"INCOME".equals(entry.kind()) || (!credit && !"BOLETO".equals(entry.method())),
            "Crédito e boleto são meios de pagamento de despesas.");
        validateAmount(entry.amount(), false);
        int count = entry.installments() == null ? 1 : entry.installments();
        long cents = entry.amount().movePointRight(2).longValueExact();
        require(count >= 1 && count <= 60 && (credit || count == 1) && cents >= count,
            "Informe até 60 parcelas de pelo menos um centavo para compras no crédito.");
        CardInfo card = card(owner, entry.cardId());
        ExistingEntry existing = entry.id() == null ? null : ensureEditable(owner, entry.id());
        YearMonth first = null;
        if (credit) {
            YearMonth purchaseMonth = YearMonth.from(entry.day());
            first = purchasePeriod(owner, card, entry.day(), existing);
            require(first.plusMonths(count - 1L).getYear() <= 2100, "A última parcela excede o período disponível.");
            if (!purchaseMonth.equals(first)) freezeCycle(owner, card, purchaseMonth);
            for (int index = 0; index < count; index++) {
                YearMonth period = first.plusMonths(index);
                ensureUnpaid(owner, card.id(), period.atDay(1));
                freezeCycle(owner, card, period);
            }
        }
        String month = (first == null ? YearMonth.from(entry.day()) : first).toString();
        if (existing != null && existing.group() == null && count == 1) {
            db.update("""
                update entries set card_id=?,kind=?,description=?,amount=?,category=?,method=?,day=?,invoice_period=?
                where id=? and owner_id=?
                """, card.id(), entry.kind(), entry.description().strip(), entry.amount(), entry.category(),
                entry.method(), entry.day(), first == null ? null : first.atDay(1), entry.id(), owner);
            return Map.of("month", month);
        }
        if (existing != null) deleteEntry(owner, entry.id(), existing.group());
        UUID group = count == 1 ? null : existing != null && existing.group() != null ? existing.group() : UUID.randomUUID();
        for (int index = 0; index < count; index++) {
            BigDecimal amount = BigDecimal.valueOf(cents / count + (index < cents % count ? 1 : 0), 2);
            db.update("""
                insert into entries(owner_id,card_id,kind,description,amount,category,method,day,invoice_period,
                    installment_group,installment_number,installment_count) values (?,?,?,?,?,?,?,?,?,?,?,?)
                """, owner, card.id(), entry.kind(), entry.description().strip(), amount, entry.category(),
                entry.method(), entry.day(), first == null ? null : first.plusMonths(index).atDay(1),
                group, group == null ? null : index + 1, group == null ? null : count);
        }
        return Map.of("month", month);
    }

    @DeleteMapping("/entries/{id}")
    @Transactional
    void delete(@PathVariable long id, HttpServletRequest request) {
        long owner = writeOwner(request);
        lockOwner(owner);
        deleteEntry(owner, id, ensureEditable(owner, id).group());
    }

    private void deleteEntry(long owner, long id, UUID group) {
        if (group == null) db.update("delete from entries where owner_id=? and id=?", owner, id);
        else db.update("delete from entries where owner_id=? and installment_group=?", owner, group);
    }

    @PostMapping("/invoice/pay")
    @Transactional
    void pay(@RequestParam String month, @RequestParam(required = false) Long card, HttpServletRequest request) {
        long owner = writeOwner(request);
        lockOwner(owner);
        YearMonth period = parseMonth(month);
        CardInfo selected = card(owner, card);
        require(cycle(owner, selected, period).closesOn().isBefore(today()), "A fatura ainda está aberta.");
        ensureUnpaid(owner, selected.id(), period.atDay(1));
        BigDecimal amount = invoice(owner, selected.id(), period);
        require(amount.signum() > 0, "A fatura está sem compras.");
        db.update("insert into invoice_payments(owner_id,card_id,period,paid_on,amount) values (?,?,?,?,?)",
            owner, selected.id(), period.atDay(1), today(), amount);
    }

    private List<Entry> entries(long owner, List<Long> cards, YearMonth period) {
        if (cards.isEmpty()) return List.of();
        LocalDate start = period.atDay(1);
        LocalDate end = period.atEndOfMonth();
        List<Object> args = new ArrayList<>(List.of(end, owner));
        args.addAll(cards);
        args.addAll(List.of(start, start, end));
        return db.query("""
            select e.id,e.card_id,e.kind,e.description,e.amount,e.category,e.method,e.day,
                   e.installment_number,e.installment_count,
                   coalesce((select sum(part.amount) from entries part
                       where part.owner_id=e.owner_id and part.installment_group=e.installment_group), e.amount),
                   case when e.invoice_period is null then e.day
                        else greatest(e.invoice_period, least(e.day, (?::date))) end as report_day,
                   exists(select 1 from invoice_payments p
                       where p.card_id=e.card_id and (p.period=coalesce(e.invoice_period,
                           case when e.method='CREDIT' then date_trunc('month', e.day)::date end) or exists (
                           select 1 from entries part where part.owner_id=e.owner_id
                           and part.installment_group=e.installment_group and part.invoice_period=p.period))) as locked
            from entries e where e.owner_id=? and e.card_id in (%s)
                and (e.invoice_period=? or (e.invoice_period is null and e.day between ? and ?))
            order by report_day desc,e.id desc
            """.formatted(String.join(",", Collections.nCopies(cards.size(), "?"))),
            (rs, row) -> new Entry(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                rs.getBigDecimal(5), rs.getString(6), rs.getString(7), rs.getObject(8, LocalDate.class),
                rs.getObject(9, Integer.class), rs.getObject(10, Integer.class), rs.getBigDecimal(11),
                rs.getObject(12, LocalDate.class), rs.getBoolean(13)), args.toArray());
    }

    private BigDecimal balance(long owner, CardInfo card) {
        return card.initialBalance().add(db.queryForObject("""
            select coalesce(sum(case when kind='INCOME' then amount else -amount end),0)
            from entries where owner_id=? and card_id=? and method<>'CREDIT' and day<=?
            """, BigDecimal.class, owner, card.id(), today())).subtract(db.queryForObject("""
            select coalesce(sum(amount),0) from invoice_payments where owner_id=? and card_id=? and paid_on<=?
            """, BigDecimal.class, owner, card.id(), today()));
    }

    private static BigDecimal total(List<Entry> entries, String kind) {
        return entries.stream().filter(entry -> kind.equals(entry.kind())).map(Entry::amount)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal invoice(long owner, long card, YearMonth period) {
        return db.queryForObject("""
            select coalesce(sum(amount),0) from entries where owner_id=? and card_id=? and
                (invoice_period=? or (invoice_period is null and method='CREDIT' and day between ? and ?))
            """, BigDecimal.class, owner, card, period.atDay(1), period.atDay(1), period.atEndOfMonth());
    }

    private ExistingEntry ensureEditable(long owner, long id) {
        var entries = db.query("""
            select card_id,installment_group,day,coalesce(invoice_period,
                case when method='CREDIT' then date_trunc('month', day)::date end)
            from entries where owner_id=? and id=?
            """, (rs, row) -> {
                LocalDate period = rs.getObject(4, LocalDate.class);
                return new ExistingEntry(rs.getLong(1), rs.getObject(2, UUID.class), rs.getObject(3, LocalDate.class),
                    period == null ? null : YearMonth.from(period));
            }, owner, id);
        if (entries.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Lançamento indisponível.");
        ExistingEntry entry = entries.getFirst();
        if (entry.group() == null) {
            if (entry.firstPeriod() != null) ensureUnpaid(owner, entry.cardId(), entry.firstPeriod().atDay(1));
            return entry;
        }
        List<LocalDate> periods = db.queryForList("""
            select invoice_period from entries where owner_id=? and installment_group=? order by invoice_period
            """, LocalDate.class, owner, entry.group());
        periods.forEach(period -> ensureUnpaid(owner, entry.cardId(), period));
        return new ExistingEntry(entry.cardId(), entry.group(), entry.day(), YearMonth.from(periods.getFirst()));
    }

    private List<CardInfo> cards(long owner) {
        return db.query("select id,name,close_day,due_day,initial_balance from cards where owner_id=? order by id",
            CARD, owner);
    }

    /** O cartão sempre pertence ao dono da sessão. Sem id, vale o primeiro cartão do perfil. */
    private CardInfo card(long owner, Long id) {
        var found = id == null
            ? db.query("select id,name,close_day,due_day,initial_balance from cards where owner_id=? order by id limit 1",
                CARD, owner)
            : db.query("select id,name,close_day,due_day,initial_balance from cards where owner_id=? and id=?",
                CARD, owner, id);
        if (found.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Cartão indisponível.");
        return found.getFirst();
    }

    private static CardInput validCard(CardInput input, CardInput defaults) {
        String name = input.name() == null ? defaults.name() : input.name().strip();
        require(name != null && !name.isEmpty() && name.length() <= 40, "Informe um nome de até 40 caracteres.");
        int close = input.closeDay() == null ? defaults.closeDay() : input.closeDay();
        int due = input.dueDay() == null ? defaults.dueDay() : input.dueDay();
        require(validCardDay(close) && validCardDay(due), "Informe dias entre 1 e 31.");
        BigDecimal initial = input.initialBalance() == null ? defaults.initialBalance() : input.initialBalance();
        validateAmount(initial, true);
        return new CardInput(name, close, due, initial);
    }

    private YearMonth purchasePeriod(long owner, CardInfo card, LocalDate purchase, ExistingEntry existing) {
        if (existing != null && existing.cardId() == card.id() && purchase.equals(existing.day())
            && existing.firstPeriod() != null) {
            return existing.firstPeriod();
        }
        YearMonth period = YearMonth.from(purchase);
        return purchase.isAfter(cycle(owner, card, period).closesOn()) ? period.plusMonths(1) : period;
    }

    private void freezeCycle(long owner, CardInfo card, YearMonth period) {
        Cycle dates = cycle(owner, card, period);
        db.update("""
            insert into invoice_cycles(owner_id,card_id,period,closes_on,due_on) values (?,?,?,?,?)
            on conflict (card_id,period) do nothing
            """, owner, card.id(), period.atDay(1), dates.closesOn(), dates.dueOn());
    }

    private Cycle cycle(long owner, CardInfo card, YearMonth period) {
        var saved = db.query("select closes_on,due_on from invoice_cycles where owner_id=? and card_id=? and period=?",
            (rs, row) -> new Cycle(rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class)),
            owner, card.id(), period.atDay(1));
        if (!saved.isEmpty()) return saved.getFirst();
        Boolean hasLegacyPurchase = db.queryForObject("""
            select exists(select 1 from entries where owner_id=? and card_id=? and method='CREDIT'
                and invoice_period is null and day between ? and ?)
            """, Boolean.class, owner, card.id(), period.atDay(1), period.atEndOfMonth());
        if (Boolean.TRUE.equals(hasLegacyPurchase)) {
            return new Cycle(period.atEndOfMonth(), period.plusMonths(1).atDay(10));
        }
        LocalDate close = cardDate(period, card.closeDay());
        LocalDate due = cardDate(period, card.dueDay());
        return new Cycle(close, due.isAfter(close) ? due : cardDate(period.plusMonths(1), card.dueDay()));
    }

    private static LocalDate cardDate(YearMonth month, int day) {
        return month.atDay(Math.min(day, month.lengthOfMonth()));
    }

    private static boolean validCardDay(Integer day) {
        return day != null && day >= 1 && day <= 31;
    }

    void lockOwner(long owner) {
        db.queryForObject("select id from profiles where id=? for update", Long.class, owner);
    }

    private void ensureUnpaid(long owner, long card, LocalDate day) {
        Boolean paid = db.queryForObject("""
            select exists(select 1 from invoice_payments where owner_id=? and card_id=? and period=?)
            """, Boolean.class, owner, card, day.withDayOfMonth(1));
        require(!Boolean.TRUE.equals(paid), "A fatura já foi paga.");
    }

    private static String normalize(String raw) {
        String value = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (value.contains("@")) {
            require(value.length() <= 254 && value.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"), "Informe um e-mail válido.");
            return value;
        }
        String number = value.replaceAll("[ ()+.-]", "");
        if (number.matches("[0-9]{11}")) number = "55" + number;
        require(number.matches("55[1-9][0-9]9[0-9]{8}"), "Informe um celular brasileiro com DDD.");
        return "+" + number;
    }

    private static YearMonth parseMonth(String input) {
        try {
            YearMonth month = YearMonth.parse(input);
            require(month.getYear() >= 2000 && month.getYear() <= 2100, "Mês inválido.");
            return month;
        } catch (java.time.format.DateTimeParseException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Mês inválido.");
        }
    }

    private static void validateAmount(BigDecimal value, boolean signed) {
        require(value != null && (signed || value.signum() > 0) && value.scale() <= 2
            && value.abs().compareTo(new BigDecimal("9999999999.99")) <= 0, "Informe um valor válido com até duas casas decimais.");
    }

    private static boolean validPassword(String value) {
        return value != null && value.length() >= 8 && value.length() <= 128;
    }

    private static Map<String, String> signIn(HttpServletRequest request, HttpSession previous, long id) {
        endSession(previous);
        HttpSession session = request.getSession();
        session.setAttribute("owner", id);
        return Map.of("csrf", token(session));
    }

    private static void endSession(HttpSession session) {
        try {
            session.invalidate();
        } catch (IllegalStateException alreadyEnded) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "A sessão expirou. Recarregue a página.");
        }
    }

    private static String token(HttpSession session) {
        synchronized (session) {
            String token = (String) session.getAttribute("csrf");
            if (token == null) {
                token = UUID.randomUUID().toString();
                session.setAttribute("csrf", token);
            }
            return token;
        }
    }

    private static HttpSession verify(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        String token = request.getHeader("X-CSRF-Token");
        try {
            if (token != null && session != null && token.equals(session.getAttribute("csrf"))) return session;
        } catch (IllegalStateException alreadyEnded) {
            // The session may have ended while another request was in flight.
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "A sessão expirou. Recarregue a página.");
    }

    static long writeOwner(HttpServletRequest request) {
        return owner(verify(request));
    }

    static long owner(HttpSession session) {
        try {
            if (session != null && session.getAttribute("owner") instanceof Long id) return id;
        } catch (IllegalStateException alreadyEnded) {
            // Treat an invalidated session as signed out.
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Entre para acessar sua conta.");
    }

    static LocalDate today() {
        return LocalDate.now(ZONE);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
