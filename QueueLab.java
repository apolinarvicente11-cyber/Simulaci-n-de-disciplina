import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.*;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.swing.*;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.*;
import javax.imageio.ImageIO;


/**
 * QueueLab. Simulador discreto de colas con interfaz Swing y gráficas Java2D.
 * Requiere únicamente un JDK/JRE Java 17.
 */
public final class QueueLab {
    private QueueLab() {}

    public static void main(String[] args) {
        if (args.length == 1 && "--self-test".equals(args[0])) {
            if (!PruebasInternas.run()) System.exit(1);
            return;
        }
        if (args.length != 0) {
            System.err.println("Uso: java -jar QueueLab.jar [--self-test]");
            System.exit(2);
            return;
        }
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("QueueLab requiere un escritorio gráfico para abrir su ventana. Usa --self-test para validar el motor.");
            System.exit(2);
            return;
        }
        System.setProperty("awt.useSystemAAFontSettings", "on");
        SwingUtilities.invokeLater(() -> { View.theme(); new Window().setVisible(true); });
    }


    private static final class Comparison {
        public enum Metric {
            COMPLETED("Atendidos", "clientes"), REJECTED("Rechazados", "clientes"),
            WAIT("Wq · espera", "min"), SERVICE("Servicio", "min"), TOTAL("W · permanencia", "min"),
            L("L · población", "clientes"), LQ("Lq · fila", "clientes"),
            UTILIZATION("Utilización", "%"), EFFECTIVE("λ efectiva", "clientes/h"),
            EMPTY("P₀ · sistema vacío", "%"), BLOCKING("Bloqueo", "%");
            public final String label;
            public final String units;
            Metric(String label, String units) { this.label = label; this.units = units; }

            public double experimental(Run.Summary s) {
                return switch (this) {
                    case COMPLETED -> s.completed();
                    case REJECTED -> s.rejected();
                    case WAIT -> s.waitTimes().mean();
                    case SERVICE -> s.serviceTimes().mean();
                    case TOTAL -> s.totalTimes().mean();
                    case L -> s.l();
                    case LQ -> s.lq();
                    case UTILIZATION -> s.utilization() * 100;
                    case EFFECTIVE -> s.effectiveArrival();
                    case EMPTY -> s.empty() * 100;
                    case BLOCKING -> s.blocking() * 100;
                };
            }

            public double theoretical(Theory.Result t) {
                return switch (this) {
                    case COMPLETED, REJECTED -> Double.NaN;
                    case WAIT -> t.wq();
                    case SERVICE -> t.service();
                    case TOTAL -> t.w();
                    case L -> t.l();
                    case LQ -> t.lq();
                    case UTILIZATION -> t.utilization() * 100;
                    case EFFECTIVE -> t.effective();
                    case EMPTY -> t.p0() * 100;
                    case BLOCKING -> t.blocking() * 100;
                };
            }
            @Override public String toString() { return label + " (" + units + ")"; }
        }

        public record Estimate(int n, double mean, double sd, double low, double high) {}
        public record Row(Model model, Theory.Result theory, java.util.Map<Metric, Estimate> estimates) {
            public Row { estimates = java.util.Map.copyOf(estimates); }
        }

        private Comparison() {}

        // Cuantiles bilaterales de Student al 95 %. Para más de 30 grados,
        // la expansión de Cornish–Fisher conserva la corrección por muestra finita.
        private static double student95(int df) {
            double[] shortTable = {0, 12.7062, 4.30265, 3.18245, 2.77645, 2.57058, 2.44691,
                    2.36462, 2.30600, 2.26216, 2.22814, 2.20099, 2.17881, 2.16037, 2.14479,
                    2.13145, 2.11991, 2.10982, 2.10092, 2.09302, 2.08596, 2.07961, 2.07387,
                    2.06866, 2.06390, 2.05954, 2.05553, 2.05183, 2.04841, 2.04523, 2.04227};
            if (df <= 30) return shortTable[df];
            double z = 1.9599639845;
            double z2 = z * z;
            return z + (z * z2 + z) / (4.0 * df)
                    + z * (5 * z2 * z2 + 16 * z2 + 3) / (96.0 * df * df);
        }

        public static List<Row> execute(Config basis, int multi, int capacity, int repetitions, IntConsumer progress) {
            if (repetitions < 1 || repetitions > 100) throw new IllegalArgumentException("Usa de 1 a 100 repeticiones.");
            if (multi < 2 || multi > 32 || capacity < multi)
                throw new IllegalArgumentException("Usa al menos 2 estaciones y una capacidad K mayor o igual a c.");
            if (basis.arrivalPerMinute() * basis.duration() * repetitions * 4 > 8_000_000)
                throw new IllegalArgumentException("Reduce la duración o las repeticiones a 8 millones de intentos esperados.");
            SplittableRandom source = new SplittableRandom(basis.seed());
            long[] seeds = new long[repetitions];
            for (int i = 0; i < repetitions; i++) seeds[i] = source.nextLong();
            List<Row> rows = new ArrayList<>();
            int done = 0;
            for (Model model : Model.values()) {
                var samples = new EnumMap<Metric, Samples>(Metric.class);
                for (Metric metric : Metric.values()) samples.put(metric, new Samples());
                Config config = basis;
                for (long seed : seeds) {
                    config = new Config(basis.name(), model, basis.discipline(), basis.arrival(), basis.service(),
                            model.multiple() ? multi : 1, model.finite() ? capacity : 0, basis.duration(), basis.warmup(),
                            seed, basis.speed(), basis.high(), basis.medium(), basis.low());
                    Engine engine = new Engine(config);
                    engine.execute();
                    Run.Summary summary = engine.indicators();
                    for (Metric metric : Metric.values()) {
                        double value = metric.experimental(summary);
                        if (Double.isFinite(value)) samples.get(metric).add(value);
                    }
                    progress.accept(100 * ++done / (repetitions * Model.values().length));
                }
                var estimates = new EnumMap<Metric, Estimate>(Metric.class);
                for (Metric metric : Metric.values()) {
                    var d = samples.get(metric).distribution(false);
                    double half = d.n() < 2 ? Double.NaN
                            : student95(d.n() - 1)
                                    * d.deviation() / Math.sqrt(d.n());
                    estimates.put(metric, new Estimate(d.n(), d.mean(), d.deviation(), d.mean() - half, d.mean() + half));
                }
                rows.add(new Row(model, Theory.calculate(config), estimates));
            }
            return List.copyOf(rows);
        }
    }

    /** Las tasas de entrada se expresan por hora. El reloj trabaja en minutos. */
    private record Config(String name, Model model, Discipline discipline, double arrival, double service,
                         int servers, int capacity, double duration, double warmup, long seed,
                         double speed, int high, int medium, int low) {
        public Config {
            Objects.requireNonNull(name);
            Objects.requireNonNull(model);
            Objects.requireNonNull(discipline);
            name = name.strip();
            if (name.isEmpty() || name.length() > 120)
                throw new IllegalArgumentException("Escribe un nombre de 1 a 120 caracteres.");
            if (!Double.isFinite(arrival) || !Double.isFinite(service) || arrival < 0.0001
                    || service < 0.0001 || arrival > 1_000_000 || service > 1_000_000)
                throw new IllegalArgumentException("λ y μ deben estar entre 0.0001 y 1 000 000 clientes por hora.");
            if (servers < 1 || servers > 32 || (model.multiple() ? servers < 2 : servers != 1))
                throw new IllegalArgumentException("El modelo requiere una estación o entre 2 y 32, según corresponda.");
            if (model.finite() && (capacity < servers || capacity > 10_000))
                throw new IllegalArgumentException("La capacidad K debe estar entre c y 10 000.");
            if (!Double.isFinite(duration) || !Double.isFinite(warmup) || duration <= 0 || duration > 10_000_000
                    || warmup < 0 || warmup >= duration)
                throw new IllegalArgumentException("La duración debe ser mayor que cero y el calentamiento menor que la duración.");
            if (arrival / 60 * duration > 400_000)
                throw new IllegalArgumentException("Reduce λ o la duración a un máximo de 400 000 llegadas esperadas por corrida.");
            if (!Double.isFinite(speed) || speed < 0.25 || speed > 50)
                throw new IllegalArgumentException("La velocidad debe estar entre 0.25x y 50x.");
            if (high < 0 || medium < 0 || low < 0 || high > 100 || medium > 100 || low > 100 || high + medium + low != 100)
                throw new IllegalArgumentException("Los porcentajes de prioridad deben sumar 100.");
        }

        public static Config defaults() {
            return new Config("Operación normal", Model.MM1, Discipline.FIFO, 10, 15, 1, 0, 480, 0, 2026, 0.5, 20, 50, 30);
        }

        public double arrivalPerMinute() { return arrival / 60; }
        public double servicePerMinute() { return service / 60; }
        public double offeredLoad() { return arrival / (servers * service); }
        public boolean unstable() { return !model.finite() && arrival >= servers * service; }
    }

    private enum Discipline {
        FIFO("FIFO", "Primero en llegar, primero en pasar."),
        LIFO("LIFO", "Pasa el último cliente que entró en la fila."),
        SIRO("SIRO", "Se elige al azar entre quienes esperan."),
        PRIORITY("Prioridad", "Alta, media y baja. Dentro de cada clase se aplica FIFO.");

        private final String label;
        public final String description;
        Discipline(String label, String description) {
            this.label = label;
            this.description = description;
        }
        @Override public String toString() { return label; }
    }

    /** Motor secuencial. Un único propietario lo modifica en cada modo de ejecución. */
    private static final class Engine {
        private enum Scheduled { DEPARTURE, ARRIVAL }
        private record Event(double time, Scheduled type, int server) {}

        private static final double NA = Double.NaN;
        private static final int TREND_LIMIT = 2400;
        private final Config config;
        private final String id = UUID.randomUUID().toString();
        private final String date = Instant.now().toString();
        private final SplittableRandom arrivals;
        private final SplittableRandom requirements;
        private final SplittableRandom priorityRandom;
        private final WaitingLine<Visitor> queue;
        private final Desk[] desks;
        private final PriorityQueue<Event> schedule = new PriorityQueue<>(
                Comparator.comparingDouble(Event::time).thenComparing(Event::type).thenComparingInt(Event::server));
        private final ArrayList<Visitor> visitors = new ArrayList<>();
        private final ArrayList<Run.Log> events = new ArrayList<>();
        private final ArrayList<Run.Point> trend = new ArrayList<>();
        private final TreeMap<Integer, Dwell> dwell = new TreeMap<>();
        private final Samples waits = new Samples();
        private final Samples service = new Samples();
        private final Samples totals = new Samples();
        private double now;
        private double areaN;
        private double areaQ;
        private int attempts, admitted, rejected, completed, busy, maxQueue;
        private int observedAttempts, observedAdmitted, observedRejected, observedDeparted;
        private boolean windowStarted;
        private boolean finished;
        private int trendStep = 1;
        private int ticks;
        private Run.Log transition;

        private static final class Visitor {
            final long id;
            final Run.Priority priority;
            final double arrival;
            final double requirement;
            double admitted = NA, start = NA, finish = NA, scheduledEnd = NA;
            int server;
            Run.Status status = Run.Status.ARRIVING;
            Visitor(long id, Run.Priority priority, double arrival, double requirement) {
                this.id = id;
                this.priority = priority;
                this.arrival = arrival;
                this.requirement = requirement;
            }
            Run.Client snapshot() {
                return new Run.Client(id, priority, status, arrival, admitted, start, finish, scheduledEnd, server);
            }
        }

        private static final class Desk {
            Visitor visitor;
            double busyTime, service;
            int completed;
        }

        private static final class Dwell {
            double minutes;
            int visits, births, deaths;
        }

        public record Live(Config config, Run.Summary summary, List<Run.Client> waiting, List<Run.Client> active, List<Run.Log> recent,
                           List<Run.Log> animationEvents, int eventCursor, List<Run.Server> servers,
                           Run.Log transition, String next, boolean finished) {
            public Run.Client visibleClient(long id) {
                return java.util.stream.Stream.concat(waiting.stream(), active.stream())
                        .filter(client -> client.id() == id).findFirst().orElse(null);
            }
        }

        public Engine(Config config) {
            this.config = config;
            SplittableRandom root = new SplittableRandom(config.seed());
            arrivals = root.split();
            requirements = root.split();
            priorityRandom = root.split();
            queue = WaitingLine.create(config.discipline(), root.split());
            desks = IntStream.range(0, config.servers()).mapToObj(n -> new Desk()).toArray(Desk[]::new);
            schedule.add(new Event(exponential(arrivals, config.arrivalPerMinute()), Scheduled.ARRIVAL, -1));
            if (config.warmup() == 0) startWindow();
            log(Run.Kind.ADMIN, null, 0, 0, "Inicio del experimento");
            trend.add(point());
        }

        public Config config() { return config; }
        public double time() { return now; }
        public boolean finished() { return finished; }
        public Run.Summary indicators() { return summary(false); }

        public static double exponential(SplittableRandom random, double perMinute) {
            double u = Math.max(0x1.0p-53, random.nextDouble());
            return -Math.log1p(-u) / perMinute;
        }

        private double after(double interval) {
            return Math.max(Math.nextUp(now), now + interval);
        }

        /** Avanza a un objetivo absoluto con un límite de eventos para no bloquear la interfaz. */
        public void advance(double target, int budget) {
            if (finished) return;
            double end = Math.min(config.duration(), Math.max(now, target));
            while (!schedule.isEmpty() && schedule.peek().time() <= end) {
                if (budget-- <= 0) return;
                process(schedule.remove());
            }
            integrate(end);
            if (end == config.duration()) complete("Horizonte alcanzado");
        }

        public void step() {
            if (finished) return;
            if (!schedule.isEmpty() && schedule.peek().time() <= config.duration()) {
                process(schedule.remove());
            } else {
                advance(config.duration(), 1);
            }
        }

        public void execute() {
            while (!finished) {
                if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                advance(config.duration(), 2048);
            }
        }

        public void stop() {
            if (!finished) complete("Finalización anticipada");
        }

        private void complete(String message) {
            finished = true;
            log(Run.Kind.ADMIN, null, present(), present(), message);
        }

        private void process(Event event) {
            integrate(event.time());
            switch (event.type()) {
                case ARRIVAL -> arrive();
                case DEPARTURE -> depart(event.server());
            }
            sampleTrend();
        }

        private int present() { return busy + queue.size(); }
        private Dwell dwell(int n) { return dwell.computeIfAbsent(n, ignored -> new Dwell()); }
        private void startWindow() {
            windowStarted = true;
            dwell(present()).visits++;
            maxQueue = queue.size();
        }

        private void integrate(double target) {
            if (!windowStarted && target >= config.warmup()) startWindow();
            double delta = target - Math.max(now, config.warmup());
            if (delta > 0) {
                dwell(present()).minutes += delta;
                areaN += present() * delta;
                areaQ += queue.size() * delta;
                for (Desk desk : desks) {
                    if (desk.visitor != null) desk.busyTime += delta;
                }
            }
            now = target;
        }

        private Run.Priority priority() {
            if (config.discipline() != Discipline.PRIORITY) return Run.Priority.MEDIUM;
            int draw = priorityRandom.nextInt(100);
            if (draw < config.high()) return Run.Priority.HIGH;
            return draw < config.high() + config.medium() ? Run.Priority.MEDIUM : Run.Priority.LOW;
        }

        private void arrive() {
            int from = present();
            attempts++;
            if (windowStarted) observedAttempts++;
            schedule.add(new Event(after(exponential(arrivals, config.arrivalPerMinute())), Scheduled.ARRIVAL, -1));
            // Se consume el mismo requisito por intento en los cuatro modelos, incluso en los rechazos.
            Visitor visitor = new Visitor(attempts, priority(), now, exponential(requirements, config.servicePerMinute()));
            visitors.add(visitor);
            log(Run.Kind.ARRIVAL, visitor, from, from, "Llegó a la entrada");
            if (config.model().finite() && from >= config.capacity()) {
                rejected++;
                if (windowStarted) observedRejected++;
                visitor.status = Run.Status.REJECTED;
                log(Run.Kind.REJECTION, visitor, from, from, "Cupo completo");
                return;
            }
            admitted++;
            visitor.admitted = now;
            if (windowStarted) {
                observedAdmitted++;
                dwell(from).births++;
                dwell(from + 1).visits++;
            }
            log(Run.Kind.BIRTH, visitor, from, from + 1, "Pedido admitido");
            if (busy < desks.length) {
                int free = 0;
                while (desks[free].visitor != null) free++;
                start(visitor, free);
            } else {
                visitor.status = Run.Status.WAITING;
                queue.add(visitor, visitor.priority);
                if (windowStarted) maxQueue = Math.max(maxQueue, queue.size());
            }
        }

        private void start(Visitor visitor, int index) {
            Desk desk = desks[index];
            desk.visitor = visitor;
            busy++;
            visitor.start = now;
            visitor.status = Run.Status.SERVICE;
            visitor.server = index + 1;
            visitor.scheduledEnd = after(visitor.requirement);
            schedule.add(new Event(visitor.scheduledEnd, Scheduled.DEPARTURE, index));
            log(Run.Kind.START, visitor, present(), present(), "Comenzó la preparación");
        }

        private void depart(int index) {
            Desk desk = desks[index];
            Visitor visitor = desk.visitor;
            int from = present();
            visitor.finish = now;
            visitor.status = Run.Status.COMPLETED;
            completed++;
            log(Run.Kind.FINISH, visitor, from, from, "Terminó la preparación");
            desk.visitor = null;
            busy--;
            if (windowStarted) {
                observedDeparted++;
                desk.completed++;
                desk.service += visitor.finish - Math.max(visitor.start, config.warmup());
                dwell(from).deaths++;
                dwell(from - 1).visits++;
                // Cohorte por admisión y finalización dentro de la ventana.
                if (visitor.admitted >= config.warmup()) {
                    waits.add(visitor.start - visitor.arrival);
                    service.add(visitor.finish - visitor.start);
                    totals.add(visitor.finish - visitor.arrival);
                }
            }
            log(Run.Kind.DEATH, visitor, from, from - 1, "Recogió el pedido y salió");
            if (queue.size() > 0) start(queue.next(), index);
        }

        private void log(Run.Kind kind, Visitor visitor, int from, int to, String detail) {
            Run.Log row = new Run.Log(now, kind, visitor == null ? 0 : visitor.id, visitor == null ? 0 : visitor.server,
                    from, to, detail);
            events.add(row);
            if (kind == Run.Kind.BIRTH || kind == Run.Kind.DEATH) transition = row;
        }

        private Run.Point point() { return new Run.Point(now, present(), queue.size(), attempts, completed); }
        private void sampleTrend() {
            if (++ticks % trendStep != 0) return;
            trend.add(point());
            if (trend.size() >= TREND_LIMIT) {
                for (int i = 1; i < trend.size() / 2; i++) trend.set(i, trend.get(2 * i));
                trend.subList(trend.size() / 2, trend.size()).clear();
                trendStep *= 2;
            }
        }

        private double observed() { return Math.max(0, now - config.warmup()); }
        private double rate(int count) { return observed() > 0 ? count * 60.0 / observed() : NA; }
        private double timeMean(double area) { return observed() > 0 ? area / observed() : NA; }

        private Run.Summary summary(boolean quantiles) {
            Dwell empty = dwell.get(0);
            return new Run.Summary(now, observed(), attempts, admitted, rejected, completed, queue.size(), busy, maxQueue,
                    observedAttempts, observedAdmitted, observedRejected, observedDeparted, timeMean(areaN),
                    timeMean(areaQ), timeMean(empty == null ? 0 : empty.minutes),
                    timeMean((areaN - areaQ) / desks.length), rate(observedAdmitted), rate(observedDeparted),
                    observedAttempts > 0 ? (double) observedRejected / observedAttempts : NA,
                    waits.distribution(quantiles), service.distribution(quantiles), totals.distribution(quantiles));
        }

        private List<Run.Server> serverSnapshots() {
            List<Run.Server> rows = new ArrayList<>(desks.length);
            for (int i = 0; i < desks.length; i++) {
                Desk desk = desks[i];
                rows.add(new Run.Server(i + 1, desk.visitor == null ? 0 : desk.visitor.id,
                        desk.busyTime, Math.max(0, observed() - desk.busyTime), desk.completed, desk.service,
                        timeMean(desk.busyTime)));
            }
            return rows;
        }

        public int eventCount() { return events.size(); }

        public Live live() { return live(Math.max(0, events.size() - 40)); }

        public Live live(int afterEvent) {
            Event next = schedule.peek();
            String label = next == null || next.time() > config.duration() ? "Fin del horizonte"
                    : (next.type() == Scheduled.ARRIVAL ? "Llegada" : "Salida · estación " + (next.server() + 1))
                    + " a los %.2f min".formatted(next.time());
            List<Run.Client> active = new ArrayList<>(desks.length);
            for (Desk desk : desks) if (desk.visitor != null) active.add(desk.visitor.snapshot());
            int cursor = Math.max(0, Math.min(afterEvent, events.size()));
            int recentStart = Math.max(0, events.size() - 40);
            return new Live(config, summary(false), queue.stream().limit(18).map(Visitor::snapshot).toList(),
                    List.copyOf(active), List.copyOf(events.subList(recentStart, events.size())),
                    List.copyOf(events.subList(cursor, events.size())), events.size(),
                    List.copyOf(serverSnapshots()), transition, finished ? "—" : label, finished);
        }

        public Run.Client client(long id) {
            return id < 1 || id > visitors.size() ? null : visitors.get((int) id - 1).snapshot();
        }

        public Run snapshot(boolean full) {
            List<Run.Point> points = new ArrayList<>(trend);
            Run.Point end = point();
            if (!points.get(points.size() - 1).equals(end)) points.add(end);
            List<Run.State> states = dwell.entrySet().stream().map(entry -> {
                Dwell d = entry.getValue();
                return new Run.State(entry.getKey(), d.minutes, d.visits, d.births, d.deaths);
            }).toList();
            int firstClient = full ? 0 : Math.max(0, visitors.size() - 350);
            int firstEvent = full ? 0 : Math.max(0, events.size() - 600);
            return new Run(id, date, config, summary(full),
                    visitors.subList(firstClient, visitors.size()).stream().map(Visitor::snapshot).toList(),
                    events.subList(firstEvent, events.size()), serverSnapshots(), states, points,
                    waits.histogram(), service.histogram());
        }
    }

    /** Salidas de la corrida con codificación UTF-8 y escritura atómica cuando se admite. */
    private static final class Exports {
        private Exports() {}

        static void csv(Path file, Tables.Data data) throws IOException {
            replace(file, tmp -> {
                try (var writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                    writer.write('\ufeff');
                    appendCsv(writer, data.columns());
                    for (int i = 0; i < data.size(); i++) appendCsv(writer, data.row().apply(i));
                }
            });
        }

        private static void appendCsv(BufferedWriter out, Object[] row) throws IOException {
            for (int i = 0; i < row.length; i++) {
                if (i > 0) out.write(',');
                Object cell = Tables.cell(row[i]);
                String value = cell.toString();
                if (!(cell instanceof Number) && !value.isEmpty() && "=+-@\t\r\n".indexOf(value.charAt(0)) >= 0)
                    value = "'" + value;
                out.write('"');
                out.write(value.replace("\"", "\"\""));
                out.write('"');
            }
            out.write("\r\n");
        }

        static void report(Path file, Run run) throws IOException {
            replace(file, tmp -> Files.writeString(tmp, document(run), StandardCharsets.UTF_8));
        }

        static String document(Run run) {
            Config config = run.config();
            var s = run.summary();
            var theoretical = Theory.calculate(config);
            var out = new StringBuilder("QUEUELAB · INFORME DE SIMULACIÓN\n")
                    .append("════════════════════════════════════════════════════\n")
                    .append("Fecha: ").append(DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm")
                            .withZone(ZoneId.systemDefault()).format(run.instant())).append('\n')
                    .append("Experimento: ").append(config.name()).append("\n\n");
            out.append("CONFIGURACIÓN\n");
            table(out, Tables.parameters(run), 13);
            out.append("RESULTADOS EXPERIMENTALES\n");
            table(out, Tables.summary(run), 35);
            out.append("ESTADÍSTICAS Y REFERENCIA TEÓRICA\n");
            out.append("Intensidad ofrecida: ").append(Tables.percent(theoretical.rho()))
                    .append("   ·   Utilización teórica: ").append(Tables.percent(theoretical.utilization())).append('\n');
            if (!theoretical.stationary())
                out.append("El sistema ilimitado con ρ ≥ 1 carece de distribución estacionaria.\n");
            table(out, Tables.comparison(run), 14);
            out.append("NACIMIENTO Y MUERTE\n");
            boolean conservation = s.admitted() - s.completed() == s.present() && s.attempts() == s.admitted() + s.rejected();
            out.append(conservation ? "Conservación verificada. " : "Advertencia de conservación. ")
                    .append(s.admitted()).append(" − ").append(s.completed()).append(" = ").append(s.present())
                    .append(" presentes. ").append(s.attempts()).append(" = ").append(s.admitted())
                    .append(" admitidos + ").append(s.rejected()).append(" rechazos.\n");
            out.append("Los rechazos conservan el estado n. Las tasas condicionadas se expresan por hora.\n");
            table(out, Tables.states(run), 16);
            out.append("TIEMPOS DE ATENCIÓN · MUESTRA INDIVIDUAL\n");
            out.append("El CSV de clientes contiene el registro individual completo y las marcas de pendientes.\n");
            table(out, Tables.clients(run), 18);
            out.append("ANÁLISIS Y CONCLUSIONES\n");
            for (String item : Interpretation.findings(run)) out.append("• ").append(item).append('\n');
            out.append("\nLIMITACIONES\n")
                    .append("La corrida comienza vacía con llegadas Poisson y atención exponencial. ")
                    .append("Los resultados de horizonte finito pueden diferir de las fórmulas estacionarias. ")
                    .append("Los tiempos medios usan clientes con atención completa durante la ventana de observación. ")
                    .append("L y Lq se ponderan por tiempo. Los resultados teóricos son agregados para el sistema.")
                    .append('\n');
            return out.toString();
        }

        private static void table(StringBuilder out, Tables.Data data, int limit) {
            int rows = Math.min(limit, data.size());
            int columns = data.columns().length;
            String[][] cells = new String[rows + 1][columns];
            int[] widths = new int[columns];
            for (int j = 0; j < columns; j++) {
                cells[0][j] = data.columns()[j];
                widths[j] = cells[0][j].length();
            }
            for (int i = 0; i < rows; i++) {
                Object[] row = data.row().apply(i);
                for (int j = 0; j < columns; j++) {
                    Object value = row[j];
                    cells[i + 1][j] = value instanceof Double d ? Tables.number(d) : Tables.cell(value).toString();
                    widths[j] = Math.max(widths[j], cells[i + 1][j].length());
                }
            }
            for (String[] row : cells) {
                for (int j = 0; j < columns; j++) {
                    if (j > 0) out.append("  |  ");
                    out.append(row[j]);
                    if (j < columns - 1) out.append(" ".repeat(widths[j] - row[j].length()));
                }
                out.append('\n');
            }
            if (rows < data.size()) out.append("Vista de ").append(rows).append(" de ").append(data.size()).append(" filas.\n");
            out.append('\n');
        }

        static void png(Path file, Charts.Graph graph) throws IOException {
            replace(file, tmp -> {
                if (!ImageIO.write(new PlotPanel(graph).image(), "png", tmp.toFile()))
                    throw new IOException("El codificador PNG del JDK no está disponible.");
            });
        }

        private static void replace(Path file, Window.Write write) throws IOException {
            Path output = file.toAbsolutePath();
            Path temporary = Files.createTempFile(output.getParent(), ".queuelab-", ".part");
            try {
                write.run(temporary);
                try { Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException ex) { Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING); }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    private static final class Interpretation {
        private Interpretation() {}

        public static List<String> findings(Run r) {
            var s = r.summary();
            var theory = Theory.calculate(r.config());
            List<String> result = new ArrayList<>();
            if (!theory.stationary())
                result.add("La demanda ofrecida iguala o excede la capacidad de servicio. La corrida de horizonte finito se puede simular, pero la cola ilimitada carece de una distribución estacionaria.");
            if (s.observed() == 0) result.add("La corrida terminó antes de observar tiempo útil. Amplía el horizonte o ajusta el calentamiento.");
            if (s.observedRejected() > 0)
                result.add("Hubo " + s.observedRejected() + " rechazos en la ventana (" + Tables.percent(s.blocking())
                        + " de los intentos). Compara un cupo mayor y más estaciones para evaluar el intercambio entre espera y admisión.");
            if (s.utilization() >= .85)
                result.add("La ocupación media fue " + Tables.percent(s.utilization()) + ". Evalúa otra estación o un servicio más rápido para reducir el riesgo de congestión.");
            else if (s.utilization() <= .30 && s.observedDeparted() > 0)
                result.add("La ocupación media fue " + Tables.percent(s.utilization()) + ". Compara con menos estaciones cuando sea posible y verifica el efecto sobre espera y rechazo.");
            if (s.waitTimes().n() > 0) {
                result.add("La cohorte de " + s.waitTimes().n() + " servicios terminados registró una espera media de "
                        + Tables.shortNumber(s.waitTimes().mean()) + " min y P95 de " + Tables.shortNumber(s.waitTimes().p95()) + " min.");
                if (s.waitTimes().mean() > s.serviceTimes().mean())
                    result.add("La espera media superó el tiempo medio de atención. Prueba aumentar la capacidad de servicio bajo la misma demanda.");
                if (theory.stationary())
                    result.add("La diferencia absoluta de Wq frente al valor estacionario fue de "
                            + Tables.shortNumber(Math.abs(s.waitTimes().mean() - theory.wq()))
                            + " min. Usa repeticiones independientes para estimar la variación entre corridas.");
            } else result.add("La cohorte de tiempos está vacía. Extiende la corrida para observar clientes admitidos y atendidos dentro de la ventana.");
            if (s.present() > 0)
                result.add("Quedaron " + s.present() + " clientes en el local al cierre. Sus tiempos incompletos quedaron fuera de la cohorte de servicios terminados.");
            return List.copyOf(result);
        }
    }

    private enum Model {
        MM1("M/M/1", false, false, "Una estación · sin límite"),
        MMC("M/M/c", true, false, "Varias estaciones · sin límite"),
        MM1K("M/M/1/K", false, true, "Una estación · cupo limitado"),
        MMCK("M/M/c/K", true, true, "Varias estaciones · cupo limitado");

        private final String label;
        private final boolean multiple;
        private final boolean finite;
        public final String description;

        Model(String label, boolean multiple, boolean finite, String description) {
            this.label = label;
            this.multiple = multiple;
            this.finite = finite;
            this.description = description;
        }

        public boolean multiple() { return multiple; }
        public boolean finite() { return finite; }
        @Override public String toString() { return label; }
    }

    /** Autopruebas reproducibles que se ejecutan sin crear componentes Swing. */
    private static final class PruebasInternas {
        private PruebasInternas() {}
        @FunctionalInterface private interface Check { void run() throws Exception; }
        private record Test(String description, Check check) {}

        static boolean run() {
            var tests = List.of(
                    new Test("Ejemplo académico M/M/1 y ley de Little", PruebasInternas::exampleFromNotes),
                    new Test("Erlang C y normalización de la cola geométrica", PruebasInternas::erlangCAndGeometricTail),
                    new Test("M/M/1/K con λ igual a μ", PruebasInternas::uniformFiniteAtEqualRates),
                    new Test("Cupo finito saturado, tasas de nacimiento y muerte", PruebasInternas::saturatedFiniteAndBirthDeathRates),
                    new Test("Normalización numérica en una cadena grande", PruebasInternas::logDomainAvoidsOverflow),
                    new Test("Inestabilidad ilimitada y validación de parámetros", PruebasInternas::infiniteCriticalIsUnstableAndInputValidation),
                    new Test("Cuatro modelos, cupo máximo, rechazo, conservación y servidores", PruebasInternas::fourModelsRespectEventsCapacityAndConservation),
                    new Test("FIFO, LIFO, prioridad y SIRO reproducible sin expropiación", PruebasInternas::disciplinesChooseFromActualWaitingWithoutPreemption),
                    new Test("Integrales temporales y calentamiento", PruebasInternas::integralsAndWarmupUseTimeInsteadOfSamples),
                    new Test("Paso a paso, finalización, reinicio y clientes pendientes", PruebasInternas::steppingStoppingAndReinitializing),
                    new Test("Corrida larga, tiempos positivos y horizonte", PruebasInternas::longFixedSeedApproachesStationaryValuesAndBoundsVisualPoints),
                    new Test("Semillas comunes y llegadas reproducibles", PruebasInternas::arrivalStreamMatchesAcrossComparedModels),
                    new Test("Comparador de las cuatro familias y resultados reproducibles", PruebasInternas::compareModels),
                    new Test("Informe TXT y exportaciones CSV con caracteres especiales", PruebasInternas::exportFiles),
                    new Test("Gráficas con datos reales y renderización Java2D", PruebasInternas::graphImages));
            int passed = 0;
            for (var test : tests) {
                try {
                    test.check().run();
                    System.out.println("OK  " + test.description());
                    passed++;
                } catch (Exception | AssertionError ex) {
                    System.err.println("FALLO  " + test.description());
                    ex.printStackTrace(System.err);
                }
            }
            var academic = Theory.calculate(Config.defaults());
            System.out.printf(Locale.ROOT, "Referencia · ρ %.7f · P0 %.7f · L %.4f · Lq %.4f · W %.2f min · Wq %.2f min · servicio %.2f min%n",
                    academic.rho(), academic.p0(), academic.l(), academic.lq(), academic.w(), academic.wq(), academic.service());
            System.out.println(passed + " de " + tests.size() + " autopruebas correctas.");
            return passed == tests.size();
        }

        private static void assertTrue(boolean condition) {
            if (!condition) throw new AssertionError("Se esperaba una condición verdadera");
        }
        private static void assertFalse(boolean condition) { assertTrue(!condition); }
        private static void assertNull(Object object) { assertEquals(null, object); }
        private static void assertNotEquals(Object a, Object b) { assertFalse(Objects.equals(a, b)); }
        private static void assertEquals(Object expected, Object actual) {
            boolean same = expected instanceof Number a && actual instanceof Number b
                    ? Double.compare(a.doubleValue(), b.doubleValue()) == 0
                    : Objects.equals(expected, actual);
            if (!same) throw new AssertionError("Esperado " + expected + ", obtenido " + actual);
        }
        private static void assertEquals(double expected, double actual, double precision) {
            if (!(Math.abs(expected - actual) <= precision))
                throw new AssertionError("Esperado " + expected + ", obtenido " + actual + ", tolerancia " + precision);
        }
        private static void assertThrows(Class<? extends Exception> type, Check action) {
            try { action.run(); }
            catch (Exception e) {
                if (type.isInstance(e)) return;
                throw new AssertionError("Excepción inesperada", e);
            }
            throw new AssertionError("Se esperaba " + type.getSimpleName());
        }


        private static Config config(Model model, Discipline discipline, double lambda, double mu, int c, int k,
                             double duration, double warmup, long seed) {
            return new Config("Prueba QueueLab", model, discipline, lambda, mu, c, k, duration,
                    warmup, seed, 1, 20, 50, 30);
        }

        private static void exampleFromNotes() {
            var c = Config.defaults();
            var t = Theory.calculate(c);
            assertEquals(2.0 / 3, t.rho(), 1e-12);
            assertEquals(1.0 / 3, t.p0(), 1e-12);
            assertEquals(2, t.l(), 1e-12);
            assertEquals(4.0 / 3, t.lq(), 1e-12);
            assertEquals(12, t.w(), 1e-12);
            assertEquals(8, t.wq(), 1e-12);
            assertEquals(4, t.service(), 1e-12);
            assertEquals(10.0 / 60, c.arrivalPerMinute(), 1e-12);
            assertEquals(.25, c.servicePerMinute(), 1e-12);
            assertEquals(t.l(), t.w() * t.effective() / 60, 1e-12);
            assertEquals(t.lq(), t.wq() * t.effective() / 60, 1e-12);
            assertEquals(t.w(), t.wq() + t.service(), 1e-12);
        }

        private static void erlangCAndGeometricTail() {
            var t = Theory.calculate(config(Model.MMC, Discipline.FIFO, 10, 15, 2, 0, 50, 0, 0));
            assertEquals(.5, t.p0(), 1e-12);
            assertEquals(1.0 / 6, t.waiting(), 1e-12);
            assertEquals(1.0 / 12, t.lq(), 1e-12);
            assertEquals(.5, t.wq(), 1e-12);
            assertEquals(1.0 / 9, t.probability(2), 1e-12);
            assertEquals(1.0 / 27, t.probability(3), 1e-12);
            assertEquals(1.0, t.representedMass(200), 1e-12);
            assertEquals(.5, t.representedMass(0), 1e-12);
            assertEquals(10, t.birth(20));
            assertEquals(0, t.death(0));
            assertEquals(15, t.death(1));
            assertEquals(30, t.death(8));
        }

        private static void uniformFiniteAtEqualRates() {
            var t = Theory.calculate(config(Model.MM1K, Discipline.FIFO, 15, 15, 1, 3, 50, 0, 1));
            for (int n = 0; n <= 3; n++) assertEquals(.25, t.probability(n), 1e-12);
            assertEquals(0, t.probability(4));
            assertEquals(1, t.representedMass(3), 1e-12);
            assertEquals(.25, t.blocking(), 1e-12);
            assertEquals(.75, t.utilization(), 1e-12);
            assertEquals(11.25, t.effective(), 1e-12);
            assertEquals(1.5, t.l(), 1e-12);
        }

        private static void saturatedFiniteAndBirthDeathRates() {
            var t = Theory.calculate(config(Model.MMCK, Discipline.FIFO, 30, 10, 2, 3, 50, 0, 1));
            assertTrue(t.stationary());
            assertEquals(1.5, t.rho());
            assertEquals(30, t.birth(2));
            assertEquals(0, t.birth(3));
            assertEquals(10, t.death(1));
            assertEquals(20, t.death(3));
            assertEquals(6.75 / 15.25, t.blocking(), 1e-12);
            assertEquals(30 * (1 - t.blocking()), t.effective(), 1e-12);
            assertEquals(t.effective() / 20, t.utilization(), 1e-12);
            assertEquals(t.l(), t.w() * t.effective() / 60, 1e-12);
            assertEquals(t.wq() + t.service(), t.w(), 1e-12);
        }

        private static void logDomainAvoidsOverflow() {
            var t = Theory.calculate(config(Model.MMCK, Discipline.FIFO, 100_000, .0001, 32, 10_000, 1, 0, 1));
            assertTrue(t.stationary());
            assertEquals(1, t.representedMass(10000), 1e-10);
            assertEquals(1, t.utilization(), 1e-10);
            assertEquals(.0032, t.effective(), 1e-10);
            assertTrue(Double.isFinite(t.wq()));
        }

        private static void infiniteCriticalIsUnstableAndInputValidation() {
            var t = Theory.calculate(config(Model.MMC, Discipline.FIFO, 30, 15, 2, 0, 50, 0, 1));
            assertFalse(t.stationary());
            assertTrue(Double.isNaN(t.p0()));
            assertTrue(Double.isNaN(t.wq()));
            assertThrows(IllegalArgumentException.class,
                    () -> config(Model.MMCK, Discipline.FIFO, 10, 15, 3, 2, 50, 0, 1));
            assertThrows(IllegalArgumentException.class,
                    () -> config(Model.MM1, Discipline.FIFO, 0, 15, 1, 0, 50, 0, 1));
            assertThrows(IllegalArgumentException.class,
                    () -> config(Model.MM1, Discipline.FIFO, 10, 15, 1, 0, 50, 50, 1));
        }


        private static Run run(Config config) {
            Engine e = new Engine(config);
            e.execute();
            return e.snapshot(true);
        }

        private static void fourModelsRespectEventsCapacityAndConservation() {
            for (Model m : Model.values()) {
                var result = run(config(m, Discipline.FIFO, 35, 12, m.multiple() ? 2 : 1, m.finite() ? 4 : 0,
                        500, 35, 42));
                var s = result.summary();
                assertTrue(s.attempts() > 100);
                assertEquals(s.attempts(), s.admitted() + s.rejected());
                assertEquals(s.admitted() - s.completed(), s.present());
                assertEquals(m.finite(), s.rejected() > 0);
                assertEquals(s.admitted(), result.events().stream().filter(e -> e.kind() == Run.Kind.BIRTH).count());
                assertEquals(s.completed(), result.events().stream().filter(e -> e.kind() == Run.Kind.DEATH).count());
                assertEquals(s.observedAdmitted(), result.states().stream().mapToInt(Run.State::births).sum());
                assertEquals(s.observedDeparted(), result.states().stream().mapToInt(Run.State::deaths).sum());
                assertEquals(465, result.states().stream().mapToDouble(Run.State::minutes).sum(), 1e-10);
                double time = 0;
                int state = 0;
                Map<Integer, Long> occupied = new HashMap<>();
                for (var e : result.events()) {
                    assertTrue(e.time() >= time);
                    assertEquals(state, e.from());
                    assertEquals(state + (e.kind() == Run.Kind.BIRTH ? 1 : e.kind() == Run.Kind.DEATH ? -1 : 0), e.to());
                    time = e.time();
                    state = e.to();
                    if (m.finite()) assertTrue(state <= 4);
                    if (e.kind() == Run.Kind.START) {
                        assertTrue(e.server() >= 1 && e.server() <= result.config().servers());
                        assertNull(occupied.put(e.server(), e.client()));
                    }
                    if (e.kind() == Run.Kind.FINISH) assertEquals(e.client(), occupied.remove(e.server()));
                }
                assertEquals(s.busy(), occupied.size());
                for (var c : result.clients()) if (c.status() == Run.Status.COMPLETED) {
                    assertTrue(c.waitTime() >= 0);
                    assertTrue(c.serviceTime() > 0);
                    assertEquals(c.totalTime(), c.waitTime() + c.serviceTime(), 1e-10);
                }
            }
        }

        private static void disciplinesChooseFromActualWaitingWithoutPreemption() {
            for (Discipline discipline : Discipline.values()) {
                Config c = config(Model.MM1, discipline, 48, 16, 1, 0, 350, 0, 985);
                Run result = run(c);
                Map<Long, Run.Priority> priorities = new HashMap<>();
                for (var client : result.clients()) priorities.put(client.id(), client.priority());
                List<Long> waiting = new ArrayList<>();
                long active = -1;
                int selections = 0;
                for (var e : result.events()) {
                    if (e.kind() == Run.Kind.BIRTH) waiting.add(e.client());
                    if (e.kind() == Run.Kind.FINISH) {
                        assertEquals(active, e.client());
                        active = -1;
                    }
                    if (e.kind() != Run.Kind.START) continue;
                    assertEquals(-1, active);
                    assertTrue(waiting.contains(e.client()));
                    if (waiting.size() > 2) selections++;
                    long expected = switch (discipline) {
                        case FIFO -> waiting.get(0);
                        case LIFO -> waiting.get(waiting.size() - 1);
                        case SIRO -> e.client();
                        case PRIORITY -> waiting.stream().min(Comparator.comparing(priorities::get)).orElseThrow();
                    };
                    assertEquals(expected, e.client());
                    waiting.remove(e.client());
                    active = e.client();
                }
                assertTrue(selections >= 4);
                assertEquals(result.events(), run(c).events());
                assertEquals(result.clients(), run(c).clients());
                if (discipline == Discipline.SIRO) {
                    var ids = result.events().stream().filter(e -> e.kind() == Run.Kind.START).map(Run.Log::client).toList();
                    var fifo = run(config(Model.MM1, Discipline.FIFO, 48, 16, 1, 0, 350, 0, 985));
                    assertNotEquals(ids, fifo.events().stream().filter(e -> e.kind() == Run.Kind.START).map(Run.Log::client).toList());
                }
            }
        }

        private static void integralsAndWarmupUseTimeInsteadOfSamples() {
            Config c = config(Model.MMCK, Discipline.FIFO, 19, 15, 2, 5, 400, 132.4, 123);
            Run r = run(c);
            double n = 0, q = 0, integrationTime = 0, empty = 0;
            for (int i = 1; i < r.trend().size(); i++) {
                var from = r.trend().get(i - 1);
                var to = r.trend().get(i);
                double dt = Math.max(0, to.time() - Math.max(from.time(), c.warmup()));
                n += dt * from.present();
                q += dt * from.queue();
                if (from.present() == 0) empty += dt;
                integrationTime += dt;
            }
            assertEquals(400 - 132.4, integrationTime, 1e-10);
            assertEquals(n / integrationTime, r.summary().l(), 1e-11);
            assertEquals(q / integrationTime, r.summary().lq(), 1e-11);
            assertEquals(empty / integrationTime, r.summary().empty(), 1e-11);
            assertEquals(r.summary().utilization(), r.servers().stream().mapToDouble(Run.Server::utilization).average().orElseThrow(), 1e-11);
            assertEquals(r.summary().waitTimes().n(), r.clients().stream()
                    .filter(client -> client.status() == Run.Status.COMPLETED && client.admitted() >= c.warmup()).count());
            Run without = run(config(Model.MMCK, Discipline.FIFO, 19, 15, 2, 5, 400, 0, 123));
            assertEquals(without.clients(), r.clients());
            assertEquals(without.events(), r.events());
        }

        private static void steppingStoppingAndReinitializing() {
            Config c = Config.defaults();
            var engine = new Engine(c);
            assertEquals(0, engine.time());
            assertTrue(Double.isNaN(engine.indicators().l()));
            engine.step();
            double first = engine.time();
            assertTrue(first > 0);
            assertEquals(1, engine.indicators().attempts());
            engine.stop();
            engine.advance(480, 10000);
            assertEquals(first, engine.time());
            assertTrue(engine.finished());
            assertEquals(1, engine.indicators().present());
            var pending = engine.snapshot(true).clients().get(0);
            assertTrue(Double.isNaN(pending.serviceTime()));
            assertTrue(Double.isNaN(pending.totalTime()));
            var clean = new Engine(c);
            assertEquals(0, clean.indicators().attempts());
            clean.step();
            assertEquals(first, clean.time());
            clean.execute();
            assertEquals(480, clean.time());
            assertEquals(run(c).events(), clean.snapshot(true).events());
        }

        private static void longFixedSeedApproachesStationaryValuesAndBoundsVisualPoints() {
            Run r = run(config(Model.MM1, Discipline.FIFO, 10, 15, 1, 0, 300_000, 6_000, 2026));
            var s = r.summary();
            assertTrue(s.completed() > 45_000);
            assertEquals(2, s.l(), .16);
            assertEquals(8, s.waitTimes().mean(), 1.1);
            assertEquals(1.0 / 3, s.empty(), .025);
            assertEquals(4, s.serviceTimes().mean(), .12);
            assertTrue(r.trend().size() <= 2401);
        }

        private static void arrivalStreamMatchesAcrossComparedModels() {
            Run a = run(config(Model.MM1, Discipline.FIFO, 30, 15, 1, 0, 480, 0, 44));
            Run b = run(config(Model.MMCK, Discipline.FIFO, 30, 15, 3, 4, 480, 0, 44));
            assertEquals(a.clients().stream().map(Run.Client::arrival).toList(),
                    b.clients().stream().map(Run.Client::arrival).toList());
            for (int i = 0; i < a.clients().size(); i++) {
                var x = a.clients().get(i); var y = b.clients().get(i);
                if (x.status() == Run.Status.COMPLETED && y.status() == Run.Status.COMPLETED)
                    assertEquals(x.serviceTime(), y.serviceTime(), 1e-12);
            }
        }

        private static void compareModels() {
            var config = config(Model.MMCK, Discipline.FIFO, 22, 15, 3, 7, 1500, 100, 2026);
            var rows = Comparison.execute(config, 3, 7, 5, ignored -> {});
            var repeat = Comparison.execute(config, 3, 7, 5, ignored -> {});
            assertEquals(List.of(Model.values()), rows.stream().map(Comparison.Row::model).toList());
            assertFalse(rows.get(0).theory().stationary());
            assertTrue(rows.get(2).theory().stationary());
            assertEquals(0, rows.get(0).estimates().get(Comparison.Metric.REJECTED).mean());
            assertTrue(rows.get(2).estimates().get(Comparison.Metric.REJECTED).mean() > 0);
            assertTrue(rows.get(1).estimates().get(Comparison.Metric.COMPLETED).mean() >
                    rows.get(0).estimates().get(Comparison.Metric.COMPLETED).mean());
            for (int j = 0; j < rows.size(); j++) assertEquals(rows.get(j).estimates(), repeat.get(j).estimates());
        }

        private static void exportFiles() throws IOException {
            var temp = Files.createTempDirectory("queuelab-pruebas-");
            try {
                Run run = run(config(Model.MMCK, Discipline.FIFO, 31, 12, 2, 4, 180, 0, 2026));
                var report = temp.resolve("reporte.txt");
                var clients = temp.resolve("clientes.csv");
                var indicators = temp.resolve("indicadores.csv");
                var comparison = temp.resolve("comparacion.csv");
                var escaped = temp.resolve("comillas.csv");

                Exports.report(report, run);
                Exports.csv(clients, Tables.clients(run));
                Exports.csv(indicators, Tables.summary(run));
                Exports.csv(comparison, ComparePanel.fullTable(Comparison.execute(run.config(), 2, 4, 1, ignored -> {})));
                Exports.csv(escaped, Tables.list(new String[]{"Texto"}, List.<Object[]>of(new Object[]{"á,\"b\"\nc"})));
                String reportText = Files.readString(report, StandardCharsets.UTF_8);
                assertTrue(reportText.contains("NACIMIENTO Y MUERTE"));
                assertTrue(reportText.contains("TIEMPOS DE ATENCIÓN"));
                assertTrue(reportText.contains("CONCLUSIONES"));
                assertTrue(reportText.contains("Conservación verificada"));
                assertFalse(reportText.contains("NaN"));
                assertFalse(reportText.contains("Infinity"));
                assertEquals(run.clients().size() + 1L, Files.readString(clients).lines().count());
                assertTrue(Files.readString(indicators).contains("\"Utilización\""));
                assertTrue(Files.readString(comparison).contains("\"M/M/c/K\""));
                assertEquals("\uFEFF\"Texto\"\r\n\"á,\"\"b\"\"\nc\"\r\n", Files.readString(escaped));
            } finally {
                try (var files = Files.list(temp)) {
                    for (var file : files.toList()) Files.delete(file);
                }
                Files.delete(temp);
            }
        }

        private static void graphImages() {
            Run run = run(config(Model.MMCK, Discipline.FIFO, 22, 15, 2, 4, 420, 0, 2026));
            assertEquals(run.summary().waitTimes().n(), Arrays.stream(run.waits().counts()).sum());
            assertEquals(run.summary().serviceTimes().n(), Arrays.stream(run.services().counts()).sum());
            var flow = Charts.create(Charts.Type.FLOW, run);
            double[] arrivals = flow.series().get(0).values();
            double[] exits = flow.series().get(1).values();
            assertEquals(run.summary().attempts(), arrivals[arrivals.length - 1]);
            assertEquals(run.summary().completed(), exits[exits.length - 1]);
            for (var type : Charts.Type.values()) {
                var image = new PlotPanel(Charts.create(type, run)).image();
                assertTrue(image.getWidth() >= 800 && image.getHeight() >= 400);
                long ink = 0;
                for (int y = 60; y < image.getHeight() - 70; y += 2)
                    for (int x = 75; x < image.getWidth() - 25; x += 2)
                        if (image.getRGB(x, y) == Charts.EXPERIMENTAL.getRGB()) ink++;
                assertTrue(ink > 0);
            }
        }
    }

    private record Run(String id, String date, Config config, Summary summary, List<Client> clients,
                      List<Log> events, List<Server> servers, List<State> states, List<Point> trend,
                      Histogram waits, Histogram services) {
        public Run {
            clients = List.copyOf(clients);
            events = List.copyOf(events);
            servers = List.copyOf(servers);
            states = List.copyOf(states);
            trend = List.copyOf(trend);
        }

        public enum Priority {
            HIGH("Alta"), MEDIUM("Media"), LOW("Baja");
            private final String name;
            Priority(String name) { this.name = name; }
            @Override public String toString() { return name; }
        }

        public enum Status {
            ARRIVING("Llegando"), WAITING("Esperando"), SERVICE("En atención"),
            COMPLETED("Atendido"), REJECTED("Rechazado"), LEAVING("Saliendo");
            private final String name;
            Status(String name) { this.name = name; }
            @Override public String toString() { return name; }
        }

        public enum Kind {
            ARRIVAL("Llegada"), BIRTH("Nacimiento"), REJECTION("Rechazo"), START("Inicio de atención"),
            FINISH("Fin de atención"), DEATH("Muerte"), ADMIN("Administrativo");
            private final String name;
            Kind(String name) { this.name = name; }
            @Override public String toString() { return name; }
        }

        public record Client(long id, Priority priority, Status status, double arrival, double admitted, double start,
                             double finish, double scheduledEnd, int server) {
            public String ticket() { return "C-%03d".formatted(id); }
            public double waitTime() { return start - arrival; }
            public double serviceTime() { return finish - start; }
            public double totalTime() { return finish - arrival; }
        }

        public record Log(double time, Kind kind, long client, int server, int from, int to, String detail) {}
        public record Server(int id, long client, double busy, double idle, int completed,
                             double service, double utilization) {}
        public record State(int n, double minutes, int visits, int births, int deaths) {}
        public record Point(double time, int present, int queue, int attempts, int departed) {}
        public record Histogram(double width, int[] counts) {
            public Histogram { counts = counts.clone(); }
            @Override public int[] counts() { return counts.clone(); }
        }
        public record Distribution(int n, double mean, double min, double max, double median,
                                   double deviation, double p90, double p95) {}
        public record Summary(double time, double observed, int attempts, int admitted, int rejected, int completed,
                              int waiting, int busy, int maxQueue, int observedAttempts, int observedAdmitted,
                              int observedRejected, int observedDeparted, double l, double lq, double empty,
                              double utilization, double effectiveArrival, double effectiveDeparture, double blocking,
                              Distribution waitTimes, Distribution serviceTimes, Distribution totalTimes) {
            public int present() { return waiting + busy; }
        }

        public Instant instant() { return Instant.parse(date); }
    }

    private static final class Samples {
        private double[] values = new double[64];
        private int size;
        private double mean;
        private double squares;
        private double min = Double.POSITIVE_INFINITY;
        private double max = Double.NEGATIVE_INFINITY;

        public void add(double value) {
            if (size == values.length) values = Arrays.copyOf(values, values.length * 2);
            values[size++] = value;
            double delta = value - mean;
            mean += delta / size;
            squares += delta * (value - mean);
            min = Math.min(min, value);
            max = Math.max(max, value);
        }

        public double mean() { return size == 0 ? Double.NaN : mean; }

        public Run.Distribution distribution(boolean quantiles) {
            double[] sorted = quantiles && size > 0 ? Arrays.copyOf(values, size) : new double[0];
            Arrays.sort(sorted);
            return new Run.Distribution(size, mean(), size > 0 ? min : Double.NaN, size > 0 ? max : Double.NaN,
                    quantile(sorted, 0.5), size > 1 ? Math.sqrt(squares / (size - 1)) : Double.NaN,
                    quantile(sorted, 0.90), quantile(sorted, 0.95));
        }

        public Run.Histogram histogram() {
            if (size == 0) return new Run.Histogram(0, new int[0]);
            int bins = max == 0 ? 1 : Math.min(18, Math.max(5, (int) Math.ceil(Math.sqrt(size))));
            double width = max == 0 ? 1 : max / bins;
            int[] counts = new int[bins];
            for (int i = 0; i < size; i++)
                counts[Math.min(bins - 1, (int) (values[i] / width))]++;
            return new Run.Histogram(width, counts);
        }

        private double quantile(double[] sorted, double p) {
            if (sorted.length == 0) return Double.NaN;
            double index = (sorted.length - 1) * p;
            int low = (int) index;
            int high = Math.min(low + 1, sorted.length - 1);
            return sorted[low] + (index - low) * (sorted[high] - sorted[low]);
        }
    }

    private static final class Tables {
        private Tables() {}
        public record Data(String[] columns, int size, IntFunction<Object[]> row) {}
        public static String number(double n) { return Double.isFinite(n) ? String.format(Locale.forLanguageTag("es-MX"), "%.3f", n) : "N/D"; }
        public static String shortNumber(double n) { return Double.isFinite(n) ? String.format(Locale.forLanguageTag("es-MX"), "%.2f", n) : "N/D"; }
        public static String percent(double fraction) { return Double.isFinite(fraction) ? shortNumber(100 * fraction) + " %" : "N/D"; }
        public static String clock(double minutes) {
            long seconds = Math.max(0, (long) Math.floor(minutes * 60));
            return "%02d:%02d:%02d".formatted(seconds / 3600, seconds / 60 % 60, seconds % 60);
        }
        public static Data list(String[] columns, List<Object[]> rows) { return new Data(columns, rows.size(), rows::get); }
        public static Object cell(Object value) {
            if (value instanceof Double d && !Double.isFinite(d)) return "N/D";
            return value == null ? "—" : value;
        }

        public static Data parameters(Run r) {
            var c = r.config();
            return list(new String[]{"Parámetro", "Valor", "Unidad"}, List.of(
                    new Object[]{"Experimento", c.name(), ""}, new Object[]{"Modelo", c.model(), "Kendall"},
                    new Object[]{"Disciplina", c.discipline(), ""}, new Object[]{"λ", c.arrival(), "clientes/h"},
                    new Object[]{"μ por servidor", c.service(), "clientes/h"}, new Object[]{"c", c.servers(), "servidores"},
                    new Object[]{"K", c.model().finite() ? c.capacity() : "∞", "clientes"},
                    new Object[]{"Duración prevista", c.duration(), "min"}, new Object[]{"Calentamiento", c.warmup(), "min"},
                    new Object[]{"Semilla", Long.toString(c.seed()), ""}, new Object[]{"Velocidad inicial", c.speed(), "×"},
                    new Object[]{"Prioridades alta / media / baja", c.high() + " / " + c.medium() + " / " + c.low(), "%"},
                    new Object[]{"ID", r.id(), ""}, new Object[]{"Fecha de inicio (UTC)", r.date(), ""}));
        }

        public static Data summary(Run r) {
            var s = r.summary();
            return list(new String[]{"Indicador", "Valor", "Unidad / ventana"}, List.of(
                    new Object[]{"Tiempo ejecutado", s.time(), "min"}, new Object[]{"Observación", s.observed(), "min tras calentamiento"},
                    new Object[]{"Intentos", s.attempts(), "corrida"}, new Object[]{"Admitidos", s.admitted(), "corrida"},
                    new Object[]{"Rechazados", s.rejected(), "corrida"}, new Object[]{"Atendidos / salidas", s.completed(), "corrida"},
                    new Object[]{"En fila", s.waiting(), "instantáneo"}, new Object[]{"En servicio", s.busy(), "instantáneo"},
                    new Object[]{"Pendientes / presentes", s.present(), "instantáneo"}, new Object[]{"Fila máxima", s.maxQueue(), "ventana"},
                    new Object[]{"Intentos observados", s.observedAttempts(), "ventana"}, new Object[]{"Nacimientos observados", s.observedAdmitted(), "ventana"},
                    new Object[]{"Rechazos observados", s.observedRejected(), "ventana"}, new Object[]{"Muertes observadas", s.observedDeparted(), "ventana"},
                    new Object[]{"Wq · espera", s.waitTimes().mean(), "min"}, new Object[]{"Servicio promedio", s.serviceTimes().mean(), "min"},
                    new Object[]{"W · permanencia", s.totalTimes().mean(), "min"}, new Object[]{"Espera mínima", s.waitTimes().min(), "min"},
                    new Object[]{"Espera máxima", s.waitTimes().max(), "min"}, new Object[]{"Mediana de espera", s.waitTimes().median(), "min"},
                    new Object[]{"Desviación de espera", s.waitTimes().deviation(), "min"}, new Object[]{"P90 de espera", s.waitTimes().p90(), "min"},
                    new Object[]{"P95 de espera", s.waitTimes().p95(), "min"}, new Object[]{"Clientes en la cohorte de tiempos", s.waitTimes().n(), "clientes"},
                    new Object[]{"L · población temporal", s.l(), "clientes"}, new Object[]{"Lq · fila temporal", s.lq(), "clientes"},
                    new Object[]{"Utilización", 100 * s.utilization(), "%"}, new Object[]{"Sistema vacío", 100 * s.empty(), "%"},
                    new Object[]{"Bloqueo", 100 * s.blocking(), "%"}, new Object[]{"Admisiones efectivas", s.effectiveArrival(), "clientes/h"},
                    new Object[]{"Salidas efectivas", s.effectiveDeparture(), "clientes/h"}));
        }

        public static Data clients(Run r) {
            return new Data(new String[]{"ID", "Turno", "Prioridad", "Llegada (min)", "Admisión (min)", "Inicio (min)",
                    "Fin (min)", "Espera (min)", "Servicio (min)", "Total (min)", "Estación", "Estado"},
                    r.clients().size(), i -> {
                        var c = r.clients().get(i);
                        return new Object[]{c.id(), c.ticket(), c.priority(), c.arrival(), c.admitted(),
                                Double.isFinite(c.start()) ? c.start() : pending(c),
                                Double.isFinite(c.finish()) ? c.finish() : pending(c),
                                Double.isFinite(c.waitTime()) ? c.waitTime() : pending(c),
                                Double.isFinite(c.serviceTime()) ? c.serviceTime() : pending(c),
                                Double.isFinite(c.totalTime()) ? c.totalTime() : pending(c), c.server() == 0 ? "—" : c.server(), c.status()};
                    });
        }

        private static Object pending(Run.Client c) {
            return c.status() == Run.Status.REJECTED ? "—" : "Pendiente";
        }

        public static Data events(Run r) {
            return new Data(new String[]{"Tiempo (min)", "Reloj", "Tipo", "Turno", "Estación", "Desde n", "Hacia n", "Detalle"},
                    r.events().size(), i -> {
                        var e = r.events().get(i);
                        return new Object[]{e.time(), clock(e.time()), e.kind(), e.client() == 0 ? "—" : "C-%03d".formatted(e.client()),
                                e.server() == 0 ? "—" : e.server(), e.from(), e.to(), e.detail()};
                    });
        }

        public static Data servers(Run r) {
            return new Data(new String[]{"Estación", "Ocupado (min)", "Disponible (min)", "Atendidos en ventana",
                    "Servicio completado dentro de ventana (min)", "Utilización (%)"}, r.servers().size(), i -> {
                var s = r.servers().get(i);
                return new Object[]{s.id(), s.busy(), s.idle(), s.completed(), s.service(), 100 * s.utilization()};
            });
        }

        public static Map<Integer, Run.State> byState(Run run) {
            Map<Integer, Run.State> result = new HashMap<>();
            run.states().forEach(state -> result.put(state.n(), state));
            return result;
        }

        public static Run.State state(Map<Integer, Run.State> states, int n) {
            return states.getOrDefault(n, new Run.State(n, 0, 0, 0, 0));
        }

        public static double experimental(Run run, Run.State state) {
            return run.summary().observed() > 0 ? state.minutes() / run.summary().observed() : Double.NaN;
        }

        public static Data states(Run r) {
            Theory.Result t = Theory.calculate(r.config());
            Map<Integer, Run.State> states = byState(r);
            int last = r.config().model().finite() ? r.config().capacity() :
                    Math.max(12, r.states().stream().mapToInt(Run.State::n).max().orElse(0));
            return new Data(new String[]{"n", "λn (/h)", "μn (/h)", "Nacimientos", "Muertes", "Permanencia (min)",
                    "Visitas", "λ obs. (/h)", "μ obs. (/h)", "Pn teórica", "Pn experimental", "ΔP exp. − teo."},
                    last + 1, i -> {
                        var s = state(states, i);
                        double actual = experimental(r, s);
                        double theoretical = t.probability(i);
                        return new Object[]{i, t.birth(i), t.death(i), s.births(), s.deaths(), s.minutes(), s.visits(),
                                s.minutes() > 0 ? 60 * s.births() / s.minutes() : Double.NaN,
                                s.minutes() > 0 ? 60 * s.deaths() / s.minutes() : Double.NaN,
                                theoretical, actual, actual - theoretical};
                    });
        }

        public static Data comparison(Run r) {
            var t = Theory.calculate(r.config());
            var metrics = Comparison.Metric.values();
            return new Data(new String[]{"Indicador", "Unidad", "Experimental", "Teórico", "Error absoluto", "Error relativo (%)"},
                    metrics.length, i -> {
                        var metric = metrics[i];
                        double observed = metric.experimental(r.summary());
                        double theoretical = metric.theoretical(t);
                        double error = Math.abs(observed - theoretical);
                        return new Object[]{metric.label, metric.units, observed, theoretical, error,
                                theoretical == 0 ? Double.NaN : 100 * error / Math.abs(theoretical)};
                    });
        }

        public static Data priorities(Run r) {
            var groups = Run.Priority.values();
            var samples = new java.util.EnumMap<Run.Priority, Samples>(Run.Priority.class);
            for (var priority : groups) samples.put(priority, new Samples());
            for (var c : r.clients()) {
                if (c.status() == Run.Status.COMPLETED && c.arrival() >= r.config().warmup()) samples.get(c.priority()).add(c.waitTime());
            }
            return new Data(new String[]{"Prioridad", "Tiempos completados", "Espera (min)", "P95 (min)"},
                    groups.length, i -> {
                        var d = samples.get(groups[i]).distribution(true);
                        return new Object[]{groups[i], d.n(), d.mean(), d.p95()};
                    });
        }
    }

    /** Distribución de la cadena nacimiento–muerte y sus momentos estacionarios. */
    private static final class Theory {
        private static final double NA = Double.NaN;

        private Theory() {}

        public record Result(Config config, boolean stationary, double rho, double utilization, double p0,
                             double l, double lq, double w, double wq, double service, double blocking,
                             double effective, double waiting, double[] prefix, double logTailBase) {
            public Result { prefix = prefix.clone(); }
            @Override public double[] prefix() { return prefix.clone(); }
            public double probability(int n) {
                if (n < 0) throw new IllegalArgumentException("Estado negativo");
                if (!stationary) return NA;
                if (n < prefix.length) return prefix[n];
                if (config.model().finite()) return 0;
                return Math.exp(logTailBase + (n - config.servers()) * Math.log(rho));
            }
            public double representedMass(int through) {
                if (!stationary) return NA;
                if (!config.model().finite() && through >= config.servers()) {
                    double logRho = Math.log(rho);
                    return -Math.expm1(logTailBase + (through + 1.0 - config.servers()) * logRho
                            - Math.log(1 - rho));
                }
                double mass = 0;
                for (int n = 0; n <= Math.min(through, prefix.length - 1); n++) mass += prefix[n];
                return mass;
            }
            public double birth(int n) {
                return config.model().finite() && n >= config.capacity() ? 0 : config.arrival();
            }
            public double death(int n) { return Math.min(n, config.servers()) * config.service(); }
        }

        public static Result calculate(Config c) {
            double rho = c.offeredLoad();
            double service = 1 / c.servicePerMinute();
            if (c.unstable())
                return new Result(c, false, rho, NA, NA, NA, NA, NA, NA, service, 0, NA, NA, new double[0], NA);
            int last = c.model().finite() ? c.capacity() : c.servers();
            double [] logWeights = new double[last + 1];
            double max = 0;
            for (int n = 1; n <= last; n++) {
                logWeights[n] = logWeights[n - 1] + Math.log(c.arrival() / (Math.min(n, c.servers()) * c.service()));
                max = Math.max(max, logWeights[n]);
            }
            boolean finite = c.model().finite();
            // En el caso infinito el último término se sustituye por la cola geométrica completa.
            double lastTerm = logWeights[last] - (finite ? 0 : Math.log1p(-rho));
            max = Math.max(max, lastTerm);
            double denominator = Math.exp(lastTerm - max);
            for (int n = 0; n < last; n++) denominator += Math.exp(logWeights[n] - max);
            double logOffset = Math.log(denominator);
            double[] p = new double[last + 1];
            for (int n = 0; n <= last; n++) p[n] = Math.exp(logWeights[n] - max - logOffset);
            double lq = 0;
            double busy = 0;
            double waitingMass = 0;
            if (finite) {
                for (int n = 0; n <= last; n++) {
                    lq += Math.max(0, n - c.servers()) * p[n];
                    busy += Math.min(n, c.servers()) * p[n];
                    if (n >= c.servers() && n < last) waitingMass += p[n];
                }
            } else {
                waitingMass = Math.exp(lastTerm - max - logOffset);
                lq = waitingMass * rho / (1 - rho);
                busy = c.arrival() / c.service();
            }
            double accepted = 1;
            if (finite) {
                // Sumamos directamente la masa de admisión para conservar precisión con bloqueo cercano a uno.
                accepted = 0;
                for (int n = 0; n < last; n++) accepted += p[n];
            }
            double effective = finite ? busy * c.service() : c.arrival();
            double l = lq + busy;
            double wq = lq * 60 / effective;
            double blocking = finite ? Math.min(1, p[last]) : 0;
            return new Result(c, true, rho, Math.min(1, busy / c.servers()), p[0], l, lq, l * 60 / effective,
                    wq, service, blocking, effective, waitingMass / accepted, p, logWeights[last] - max - logOffset);
        }
    }

    private interface WaitingLine<T> {
        void add(T value, Run.Priority priority);
        T next();
        Stream<T> stream();
        int size();

        static <T> WaitingLine<T> create(Discipline discipline, SplittableRandom random) {
            return switch (discipline) {
                case FIFO -> new Ordered<>(false);
                case LIFO -> new Ordered<>(true);
                case SIRO -> new RandomOrder<>(random);
                case PRIORITY -> new ByPriority<>();
            };
        }

        final class Ordered<T> implements WaitingLine<T> {
            private final ArrayDeque<T> queue = new ArrayDeque<>();
            private final boolean lifo;
            Ordered(boolean lifo) { this.lifo = lifo; }
            public void add(T value, Run.Priority ignored) { queue.addLast(value); }
            public T next() { return lifo ? queue.removeLast() : queue.removeFirst(); }
            public Stream<T> stream() {
                if (!lifo) return queue.stream();
                List<T> inServiceOrder = new ArrayList<>(queue);
                Collections.reverse(inServiceOrder);
                return inServiceOrder.stream();
            }
            public int size() { return queue.size(); }
        }

        final class ByPriority<T> implements WaitingLine<T> {
            private final List<ArrayDeque<T>> groups = List.of(new ArrayDeque<>(), new ArrayDeque<>(), new ArrayDeque<>());
            private int size;
            public void add(T value, Run.Priority priority) {
                groups.get(priority.ordinal()).addLast(value);
                size++;
            }
            public T next() {
                for (var group : groups) {
                    if (!group.isEmpty()) {
                        size--;
                        return group.removeFirst();
                    }
                }
                throw new IllegalStateException("Cola vacía");
            }
            public Stream<T> stream() { return groups.stream().flatMap(ArrayDeque::stream); }
            public int size() { return size; }
        }

        final class RandomOrder<T> implements WaitingLine<T> {
            private final ArrayList<T> values = new ArrayList<>();
            private final SplittableRandom random;
            RandomOrder(SplittableRandom random) { this.random = random; }
            public void add(T value, Run.Priority ignored) { values.add(value); }
            public T next() {
                int index = random.nextInt(values.size());
                T selected = values.get(index);
                T last = values.remove(values.size() - 1);
                if (index < values.size()) values.set(index, last);
                return selected;
            }
            public Stream<T> stream() { return values.stream(); }
            public int size() { return values.size(); }
        }
    }

    private static final class BirthPanel extends JPanel {
        private final JTable table = View.table();
        private final Diagram diagram = new Diagram();
        private final JScrollPane scroll;
        private final JLabel conservation = View.muted("Inicia una corrida para comprobar la conservación.");
        private final JLabel transition = View.muted("Última transición · —");
        private final JLabel stateInfo = View.muted(" ");
        private final JSpinner state = new JSpinner(new SpinnerNumberModel(0, 0, Integer.MAX_VALUE - 8, 1));
        private final JCheckBox follow = new JCheckBox("Seguir estado actual", true);
        private final PlotPanel chart = Charts.panel(Charts.create(Charts.Type.SYSTEM, null));
        private Run run;
        private Theory.Result theory;
        private Run.Log last;
        private java.util.Map<Integer, Run.State> states = java.util.Map.of();

        BirthPanel() {
            super(new BorderLayout());
            setOpaque(false);
            var body = View.column();
            var intro = View.panel();
            intro.add(View.section("Cadena de estados N(t)"), BorderLayout.NORTH);
            intro.add(View.paragraph("Una admisión cambia n → n + 1. Una salida tras el servicio cambia n → n − 1. Los rechazos y el paso de la fila a la estación conservan n."));
            View.add(body, View.card(intro), 10);
            var drawing = View.panel();
            follow.setOpaque(false);
            state.setPreferredSize(new Dimension(75, 29));
            state.setEnabled(false);
            follow.addActionListener(e -> {
                state.setEnabled(!follow.isSelected());
                diagram.repaint();
            });
            state.addChangeListener(e -> diagram.repaint());
            drawing.add(View.row(View.muted("Centrar en n"), state, follow, transition), BorderLayout.NORTH);
            drawing.add(diagram);
            drawing.add(stateInfo, BorderLayout.SOUTH);
            View.add(body, View.card(drawing), 10);
            var counts = View.panel();
            counts.add(View.section("Balance de clientes"), BorderLayout.NORTH);
            counts.add(conservation);
            View.add(body, View.card(counts), 10);
            View.add(body, View.card(View.tableScroll(table, 227)), 10);
            chart.setPreferredSize(new Dimension(700, 270));
            View.add(body, View.card(chart), 10);
            View.add(body, View.card(View.paragraph("Tasas experimentales: transiciones desde n ÷ horas de permanencia en n. Pn experimental: minutos en n ÷ minutos observados. Una tasa condicionada requiere tiempo observado en el estado.")), 0);
            scroll = View.scroll(body);
            add(scroll);
        }

        void revealDiagram() {
            scroll.getVerticalScrollBar().setValue(0);
        }

        void refresh(Run run, Run.Log latest) {
            this.run = run;
            if (run == null) {
                View.fillTable(table, Tables.list(new String[0], List.of()));
                conservation.setText("Inicia una corrida para comprobar la conservación.");
                conservation.setForeground(View.muted());
                stateInfo.setText(" ");
                transition.setText("Última transición · —");
                diagram.repaint();
                chart.setChart(Charts.create(Charts.Type.SYSTEM, null));
                return;
            }
            theory = Theory.calculate(run.config());
            states = Tables.byState(run);
            last = latest;
            if (last == null) {
                for (int i = run.events().size() - 1; i >= 0; i--) {
                    var e = run.events().get(i);
                    if (e.kind() == Run.Kind.BIRTH || e.kind() == Run.Kind.DEATH) { last = e; break; }
                }
            }
            var s = run.summary();
            boolean conserved = s.admitted() - s.completed() == s.present()
                    && s.attempts() == s.admitted() + s.rejected();
            conservation.setForeground(conserved ? View.MINT : View.RED);
            conservation.setText((conserved ? "" : "Advertencia de conservación   ") + s.admitted() + " admitidos − " + s.completed() + " salidas = " + s.present()
                    + " presentes    |    " + s.attempts() + " intentos = " + s.admitted() + " admitidos + " + s.rejected() + " rechazos");
            transition.setText(last == null ? "Última transición · —" : last.kind() + " · " + last.from() + " → " + last.to());
            transition.setForeground(last == null ? View.muted() : View.eventColor(last.kind()));
            stateInfo.setText("ρ ofrecida  " + Tables.percent(theory.rho()) + "    ·    Ocupación teórica  "
                    + Tables.percent(theory.utilization()) + "    ·    Estado actual  n = " + s.present()
                    + (theory.stationary() ? "" : "    ·    Sin distribución estacionaria"));
            var keys = table.getRowSorter() == null ? java.util.List.<RowSorter.SortKey>of() : table.getRowSorter().getSortKeys();
            View.fillTable(table, Tables.states(run));
            table.getRowSorter().setSortKeys(keys);
            chart.setChart(Charts.create(Charts.Type.SYSTEM, run));
            diagram.repaint();
        }

        private final class Diagram extends JPanel {
            Diagram() {
                setOpaque(false);
                setPreferredSize(new Dimension(750, 151));
                setToolTipText("Cada nodo presenta probabilidades, permanencia y visitas.");
                getAccessibleContext().setAccessibleName("Diagrama de transiciones de nacimiento y muerte");
            }
            @Override protected void paintComponent(Graphics graphics) {
                super.paintComponent(graphics);
                var g = (Graphics2D) graphics.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                if (run == null) {
                    View.font(g, 14, false, View.muted());
                    g.drawString("Inicia una simulación para activar el diagrama.", 15, 78);
                    g.dispose();
                    return;
                }
                int max = run.config().model().finite() ? run.config().capacity() : Integer.MAX_VALUE;
                int current = run.summary().present();
                int focus = Math.min(max, follow.isSelected() ? current : (Integer) state.getValue());
                int count = Math.min(5, max == Integer.MAX_VALUE ? 5 : max + 1);
                int first = Math.max(0, Math.min(focus - 2, max == Integer.MAX_VALUE ? focus : max - count + 1));
                int block = Math.max(140, (getWidth() - 44) / count);
                int cardWidth = Math.min(128, block - 30);
                int x = (getWidth() - block * count) / 2 + (block - cardWidth) / 2;
                if (first > 0) center(g, "…", x - 15, 80, 16, View.muted(), true);
                for (int i = 0; i < count; i++, x += block) {
                    int n = first + i;
                    var obs = Tables.state(states, n);
                    boolean selected = n == current;
                    g.setColor(selected ? View.softAccent() : View.bg());
                    g.fillRoundRect(x, 34, cardWidth, 105, 16, 16);
                    g.setColor(selected ? View.accent() : View.line());
                    g.drawRoundRect(x, 34, cardWidth, 105, 16, 16);
                    center(g, "n = " + n + (selected ? " · actual" : ""), x + cardWidth / 2, 57, 14, View.ink(), true);
                    center(g, "P teo. " + Tables.percent(theory.probability(n)), x + cardWidth / 2, 76, 11, View.muted(), false);
                    center(g, "P exp. " + Tables.percent(Tables.experimental(run, obs)), x + cardWidth / 2, 93, 11, View.muted(), false);
                    center(g, Tables.shortNumber(obs.minutes()) + " min", x + cardWidth / 2, 110, 11, View.muted(), false);
                    center(g, obs.visits() + " visitas", x + cardWidth / 2, 127, 11, View.muted(), false);
                    if (i < count - 1) {
                        int left = x + cardWidth + 3, right = x + block - 3;
                        boolean recentUp = last != null && last.from() == n && last.to() == n + 1;
                        boolean recentDown = last != null && last.from() == n + 1 && last.to() == n;
                        arrow(g, left, right, 64, View.MINT, recentUp);
                        arrow(g, right, left, 101, View.RED, recentDown);
                        center(g, "λ " + Tables.shortNumber(theory.birth(n)), (left + right) / 2, 26, 10, View.muted(), false);
                        center(g, "μ " + Tables.shortNumber(theory.death(n + 1)), (left + right) / 2, 140, 10, View.muted(), false);
                    }
                }
                if ((long) first + count - 1 < max) center(g, "…", x - (block - cardWidth) / 2, 80, 16, View.muted(), true);
                g.dispose();
            }

            private void center(Graphics2D g, String s, int x, int y, int size, Color color, boolean bold) {
                View.font(g, size, bold, color);
                g.drawString(s, x - g.getFontMetrics().stringWidth(s) / 2, y);
            }
            private void arrow(Graphics2D g, int x, int end, int y, Color c, boolean active) {
                g.setColor(c);
                g.setStroke(new BasicStroke(active ? 2.8f : 1.2f));
                g.drawLine(x, y, end, y);
                int d = end > x ? 1 : -1;
                g.drawLine(end, y, end - d * 6, y - 4);
                g.drawLine(end, y, end - d * 6, y + 4);
                g.setStroke(new BasicStroke(1));
            }
        }
    }

    private static final class Brand {
        private Brand() {}

        static BufferedImage image(int size) {
            var image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
            var g = image.createGraphics();
            g.scale(size / 64.0, size / 64.0);
            smooth(g);
            g.setPaint(new GradientPaint(0, 0, new Color(0xD18350), 64, 64, new Color(0x983F32)));
            g.fillRoundRect(0, 0, 64, 64, 19, 19);
            g.setColor(new Color(0xFBE6BB));
            g.setStroke(new BasicStroke(1.0f));
            g.drawRoundRect(4, 4, 56, 56, 15, 15);
            g.translate(16, 16);
            g.scale(1.75, 1.75);
            slice(g, new Color(0xFFF0C7), true);
            g.dispose();
            return image;
        }

        static Icon dot(Color color) {
            return new Icon() {
                public int getIconWidth() { return 8; }
                public int getIconHeight() { return 8; }
                public void paintIcon(Component c, Graphics src, int x, int y) {
                    var g = (Graphics2D) src.create();
                    smooth(g);
                    g.setColor(color);
                    g.fillOval(x, y, 8, 8);
                    g.dispose();
                }
            };
        }

        static Icon nav(String key, Color color) {
            return new Icon() {
                public int getIconWidth() { return 18; }
                public int getIconHeight() { return 18; }
                public void paintIcon(Component c, Graphics src, int x, int y) {
                    var g = (Graphics2D) src.create();
                    g.translate(x, y);
                    smooth(g);
                    g.setStroke(new BasicStroke(1.45f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    g.setColor(color);
                    switch (key) {
                        case "live", "order" -> slice(g, color, false);
                        case "stats" -> {
                            g.drawLine(3, 15, 16, 15);
                            g.drawLine(5, 12, 5, 9);
                            g.drawLine(9, 12, 9, 5);
                            g.drawLine(13, 12, 13, 3);
                        }
                        case "birth" -> {
                            g.drawOval(1, 7, 4, 4);
                            g.drawOval(7, 7, 4, 4);
                            g.drawOval(13, 7, 4, 4);
                            g.drawLine(5, 9, 7, 9);
                            g.drawLine(11, 9, 13, 9);
                        }
                        case "compare" -> {
                            g.drawPolyline(new int[]{3, 15, 12}, new int[]{6, 6, 3}, 3);
                            g.drawPolyline(new int[]{15, 3, 6}, new int[]{12, 12, 15}, 3);
                        }
                        case "reports" -> {
                            g.drawRoundRect(4, 2, 10, 14, 3, 3);
                            g.drawLine(7, 7, 11, 7);
                            g.drawLine(7, 10, 11, 10);
                            g.drawLine(7, 13, 10, 13);
                        }
                        case "theory" -> {
                            g.drawPolyline(new int[]{9, 5, 2, 2, 5, 9, 13, 16, 16, 13, 9},
                                    new int[]{5, 3, 3, 14, 14, 16, 14, 14, 3, 3, 5}, 11);
                            g.drawLine(9, 5, 9, 15);
                        }
                        case "time" -> {
                            g.drawOval(2, 2, 14, 14);
                            g.drawPolyline(new int[]{9, 9, 12}, new int[]{5, 9, 11}, 3);
                        }
                        case "queue" -> {
                            for (int i = 0; i < 3; i++) {
                                g.drawOval(1 + i * 6, 4, 4, 4);
                                g.drawArc(i * 6, 10, 6, 7, 0, 180);
                            }
                        }
                        case "check" -> {
                            g.drawRoundRect(2, 3, 14, 12, 4, 4);
                            g.drawPolyline(new int[]{5, 8, 13}, new int[]{9, 12, 6}, 3);
                        }
                        case "heat" -> {
                            var oven = new Path2D.Double();
                            oven.moveTo(2, 15); oven.lineTo(2, 9);
                            oven.curveTo(2, 2, 16, 2, 16, 9);
                            oven.lineTo(16, 15); oven.closePath();
                            g.draw(oven);
                            g.drawArc(6, 7, 6, 7, 30, 150);
                        }
                        default -> g.drawOval(4, 4, 10, 10);
                    }
                    g.dispose();
                }
            };
        }

        private static void slice(Graphics2D g, Color color, boolean filled) {
            var path = new Path2D.Double();
            path.moveTo(2, 15);
            path.lineTo(5, 4.5);
            path.quadTo(10, 2, 15.5, 7);
            path.closePath();
            g.setStroke(new BasicStroke(1.35f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.setColor(color);
            if (filled) g.fill(path); else g.draw(path);
            g.setColor(filled ? new Color(0xB75D40) : color);
            var crust = new Path2D.Double();
            crust.moveTo(5.5, 5.8);
            crust.quadTo(9.9, 4, 13.6, 7.2);
            g.draw(crust);
            g.fillOval(6, 7, 2, 2);
            g.fillOval(9, 7, 2, 2);
            g.fillOval(4, 10, 2, 2);
        }

        private static void smooth(Graphics2D g) {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        }
    }

    /** Construye datos de gráficas a partir de instantáneas, sin dependencias externas. */
    private static final class Charts {
        static final Color EXPERIMENTAL = new Color(0xAD5036);
        static final Color THEORETICAL = new Color(0x537A5A);
        static final Color EXITS = new Color(0x789269);

        enum Type {
            SYSTEM("Población del sistema"), QUEUE("Longitud de fila"), FLOW("Llegadas y salidas acumuladas"),
            WAIT("Histograma de espera"), SERVICE("Histograma de servicio"), DESKS("Utilización por estación"),
            STATES("Probabilidad de estados"), THEORY("Tiempos teóricos y experimentales");
            private final String title;
            Type(String title) { this.title = title; }
            @Override public String toString() { return title; }
        }

        record Series(String name, Color color, double[] time, double[] values) {}
        record Graph(String title, String horizontal, String vertical, List<String> categories,
                     List<Series> series, String detail) {}

        private Charts() {}

        static PlotPanel panel(Graph data) { return new PlotPanel(data); }

        static Graph create(Type type, Run run) {
            return switch (type) {
                case SYSTEM, QUEUE, FLOW -> timeline(type, run);
                case WAIT, SERVICE -> histogram(type, run == null ? null : type == Type.WAIT ? run.waits() : run.services());
                case DESKS -> utilization(type, run);
                case STATES -> states(type, run);
                case THEORY -> times(type, run);
            };
        }

        private static Graph timeline(Type type, Run run) {
            double[] x = run == null || run.summary().time() <= 0 ? new double[0] : run.trend().stream().mapToDouble(Run.Point::time).toArray();
            double[] y = new double[x.length], secondary = new double[x.length];
            for (int i = 0; i < x.length; i++) {
                Run.Point point = run.trend().get(i);
                y[i] = switch (type) {
                    case SYSTEM -> point.present();
                    case QUEUE -> point.queue();
                    default -> point.attempts();
                };
                secondary[i] = point.departed();
            }
            String seriesName = switch (type) {
                case SYSTEM -> "N(t) · presentes";
                case QUEUE -> "Q(t) · esperando";
                default -> "Intentos de llegada";
            };
            var main = new Series(seriesName, EXPERIMENTAL, x, y);
            List<Series> data = type == Type.FLOW ? List.of(main, new Series("Salidas", EXITS, x, secondary)) : List.of(main);
            return new Graph(type.toString(), "Tiempo simulado (min)", "Clientes", List.of(), data,
                    "Trayectoria escalonada. La gráfica reduce puntos en corridas largas.");
        }

        private static Graph histogram(Type type, Run.Histogram histogram) {
            var labels = new ArrayList<String>();
            if (histogram == null || histogram.counts().length == 0)
                return new Graph(type.toString(), "Intervalo de tiempo (min)", "Frecuencia", labels, List.of(), "");
            int[] counts = histogram.counts();
            double[] y = new double[counts.length];
            for (int i = 0; i < counts.length; i++) {
                y[i] = counts[i];
                labels.add(axisLabel(i * histogram.width()));
            }
            return new Graph(type.toString(), "Inicio del intervalo (min)", "Clientes atendidos", labels,
                    List.of(new Series("Frecuencia", EXPERIMENTAL, null, y)),
                    "Ancho del intervalo " + axisLabel(histogram.width()) + " min. Se incluyen servicios completos de la ventana.");
        }

        private static Graph utilization(Type type, Run run) {
            var labels = new ArrayList<String>();
            if (run == null)
                return new Graph(type.toString(), "Estación", "Ocupación (%)", labels, List.of(), "");
            double[] y = new double[run.servers().size()];
            for (int i = 0; i < y.length; i++) {
                var server = run.servers().get(i);
                labels.add("E" + server.id());
                y[i] = server.utilization() * 100;
            }
            return new Graph(type.toString(), "Estación", "Ocupación (%)", labels,
                    List.of(new Series("Utilización observada", EXPERIMENTAL, null, y)),
                    "Tiempo ocupado dividido entre el tiempo observado.");
        }

        private static Graph states(Type type, Run run) {
            var labels = new ArrayList<String>();
            if (run == null)
                return new Graph(type.toString(), "Clientes presentes en el local", "Probabilidad", labels, List.of(), "");
            Theory.Result theory = Theory.calculate(run.config());
            Map<Integer, Run.State> observed = Tables.byState(run);
            int max = run.config().model().finite() ? run.config().capacity() :
                    Math.max(10, observed.keySet().stream().mapToInt(Integer::intValue).max().orElse(0));
            int last = Math.min(15, max);
            boolean tail = !run.config().model().finite() || max > last;
            double[] a = new double[last + (tail ? 2 : 1)], b = new double[a.length];
            for (int i = 0; i <= last; i++) {
                labels.add(Integer.toString(i));
                a[i] = Tables.experimental(run, Tables.state(observed, i));
                b[i] = theory.probability(i);
            }
            if (tail) {
                labels.add(">" + last);
                double hours = run.states().stream().filter(s -> s.n() > last).mapToDouble(Run.State::minutes).sum();
                a[last + 1] = run.summary().observed() > 0 ? hours / run.summary().observed() : Double.NaN;
                b[last + 1] = Math.max(0, 1 - theory.representedMass(last));
            }
            return new Graph(type.toString(), "Clientes presentes en el local", "Probabilidad", labels,
                    paired(a, b), "Pn experimental se pondera por el tiempo de permanencia en n.");
        }

        private static Graph times(Type type, Run run) {
            var labels = List.of("Espera", "Servicio", "Permanencia");
            if (run == null) return new Graph(type.toString(), "Medida", "Minutos", labels, List.of(), "");
            Theory.Result theory = Theory.calculate(run.config());
            var s = run.summary();
            double[] observed = {s.waitTimes().mean(), s.serviceTimes().mean(), s.totalTimes().mean()};
            double[] expected = {theory.wq(), theory.service(), theory.w()};
            return new Graph(type.toString(), "Medida", "Minutos", labels, paired(observed, expected),
                    "Las barras sin valor disponible se omiten.");
        }

        static Graph comparison(List<Comparison.Row> rows, Comparison.Metric metric) {
            var labels = rows.stream().map(row -> row.model().toString()).toList();
            double[] a = rows.stream().mapToDouble(row -> row.estimates().get(metric).mean()).toArray();
            double[] b = rows.stream().mapToDouble(row -> metric.theoretical(row.theory())).toArray();
            return new Graph(metric.label + " por modelo", "Modelo de Kendall", metric.units, labels, paired(a, b),
                    "Promedios de corridas independientes. Los valores estacionarios no aplicables se omiten.");
        }

        private static List<Series> paired(double[] actual, double[] theory) {
            return List.of(new Series("Experimental", EXPERIMENTAL, null, actual),
                    new Series("Teórica", THEORETICAL, null, theory));
        }

        static String axisLabel(double n) {
            if (!Double.isFinite(n)) return "N/D";
            if (n == Math.rint(n) && Math.abs(n) < 10000) return Long.toString((long) n);
            if (Math.abs(n) >= 1e5 || Math.abs(n) < .001 && n != 0) return "%.1e".formatted(n);
            return new java.text.DecimalFormat("0.###").format(n);
        }
    }

    /** Componente reutilizable para curvas escalonadas, categorías y histogramas. */
    private static final class PlotPanel extends JPanel {
        private Charts.Graph chart;

        PlotPanel(Charts.Graph initial) {
            setOpaque(true);
            setBackground(View.surface());
            setPreferredSize(new Dimension(720, 335));
            setChart(initial);
        }

        void setChart(Charts.Graph data) {
            chart = data;
            getAccessibleContext().setAccessibleName(data.title());
            setToolTipText(data.detail().isBlank() ? null : data.detail());
            repaint();
        }

        BufferedImage image() {
            var image = new BufferedImage(1200, 720, BufferedImage.TYPE_INT_RGB);
            var graphics = image.createGraphics();
            draw(graphics, image.getWidth(), image.getHeight());
            graphics.dispose();
            return image;
        }

        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            var copy = (Graphics2D) g.create();
            draw(copy, getWidth(), getHeight());
            copy.dispose();
        }

        private void draw(Graphics2D g, int w, int h) {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(View.surface());
            g.fillRect(0, 0, w, h);
            if (w < 160 || h < 110) return;
            View.font(g, 17, true, View.ink());
            g.drawString(chart.title(), 28, 29);
            boolean cat = !chart.categories().isEmpty();
            var bySeries = chart.series();
            double maximum = -1, lastTime = 0;
            for (var s : bySeries) {
                for (double value : s.values()) if (Double.isFinite(value)) maximum = Math.max(maximum, value);
                if (s.time() != null && s.time().length > 0) lastTime = Math.max(lastTime, s.time()[s.time().length - 1]);
            }
            if (maximum < 0) {
                View.font(g, 14, false, View.muted());
                center(g, "Aún no hay observaciones para esta gráfica.", w / 2, h / 2);
                return;
            }

            int left = 74, right = w - 25, top = 65, bottom = Math.max(75, h - 62);
            double yStep = nice(Math.max(maximum, maximum == 0 ? 1 : 0) / 5);
            double yMax = yStep * Math.max(1, Math.ceil(maximum / yStep));
            double xStep = nice(Math.max(lastTime, lastTime == 0 ? 1 : 0) / 6);
            double xMax = xStep * Math.max(1, Math.ceil(lastTime / xStep));
            View.font(g, 12, false, View.muted());
            for (int i = 0; i <= Math.round(yMax / yStep); i++) {
                int y = y(i * yStep, yMax, top, bottom);
                g.setColor(View.line());
                g.drawLine(left, y, right, y);
                String tick = Charts.axisLabel(i * yStep);
                g.setColor(View.muted());
                g.drawString(tick, left - g.getFontMetrics().stringWidth(tick) - 9, y + 4);
            }
            g.setColor(View.muted());
            g.drawString(chart.vertical(), left, top - 11);
            g.drawLine(left, top, left, bottom);
            g.drawLine(left, bottom, right, bottom);
            center(g, chart.horizontal(), (left + right) / 2, h - 20);
            if (cat) drawBars(g, left, right, top, bottom, yMax);
            else drawLines(g, left, right, top, bottom, xMax, yMax, xStep);
            legend(g, right);
        }

        private void drawBars(Graphics2D g, int left, int right, int top, int bottom, double yMax) {
            var all = chart.series();
            int count = chart.categories().size();
            double width = (right - left) / (double) count;
            double bar = Math.min(46, width * .74 / all.size());
            int stride = Math.max(1, (int) Math.ceil(35 / width));
            for (int n = 0; n < count; n++) {
                double center = left + (n + .5) * width;
                for (int lane = 0; lane < all.size(); lane++) {
                    var s = all.get(lane);
                    double value = s.values()[n];
                    if (!Double.isFinite(value)) continue;
                    int yy = y(value, yMax, top, bottom);
                    int xx = (int) (center + (lane - all.size() / 2.0) * bar);
                    g.setColor(s.color());
                    g.fillRoundRect(xx, yy, Math.max(1, (int) bar - 2), Math.max(1, bottom - yy), 5, 5);
                }
                if (n % stride == 0) {
                    View.font(g, 11, false, View.muted());
                    center(g, chart.categories().get(n), (int) center, bottom + 18);
                }
            }
        }

        private void drawLines(Graphics2D g, int left, int right, int top, int bottom,
                               double xMax, double yMax, double xStep) {
            for (int i = 0; i <= Math.round(xMax / xStep); i++) {
                int x = x(i * xStep, xMax, left, right);
                g.setColor(View.line());
                g.drawLine(x, top, x, bottom);
                View.font(g, 11, false, View.muted());
                center(g, Charts.axisLabel(i * xStep), x, bottom + 18);
            }
            for (var series : chart.series()) {
                if (series.values().length <= 1) continue;
                int prevX = x(series.time()[0], xMax, left, right);
                int prevY = y(series.values()[0], yMax, top, bottom);
                Path2D line = new Path2D.Double();
                line.moveTo(prevX, prevY);
                for (int i = 1; i < series.values().length; i++) {
                    int nextX = x(series.time()[i], xMax, left, right);
                    int nextY = y(series.values()[i], yMax, top, bottom);
                    line.lineTo(nextX, prevY);
                    line.lineTo(nextX, nextY);
                    prevY = nextY;
                }
                g.setColor(series.color());
                g.setStroke(new BasicStroke(2.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.draw(line);
            }
        }

        private void legend(Graphics2D g, int right) {
            View.font(g, 11, false, View.muted());
            int end = right;
            List<Charts.Series> segments = chart.series();
            for (int i = segments.size() - 1; i >= 0; i--) {
                var segment = segments.get(i);
                int width = g.getFontMetrics().stringWidth(segment.name());
                int start = end - width;
                g.setColor(View.muted());
                g.drawString(segment.name(), start, 47);
                g.setColor(segment.color());
                g.fillRoundRect(start - 17, 39, 12, 9, 4, 4);
                end = start - 32;
            }
        }

        private static double nice(double suggested) {
            if (!(suggested > 0)) return 1;
            double scale = Math.pow(10, Math.floor(Math.log10(suggested)));
            double mantissa = suggested / scale;
            double step = mantissa <= 1 ? 1 : mantissa <= 2 ? 2 : mantissa <= 5 ? 5 : 10;
            return step * scale;
        }

        private static int x(double value, double max, int left, int right) {
            return left + (int) Math.round((right - left) * value / max);
        }

        private static int y(double value, double max, int top, int bottom) {
            return bottom - (int) Math.round((bottom - top) * value / max);
        }

        private static void center(Graphics2D g, String text, int middle, int y) {
            g.drawString(text, middle - g.getFontMetrics().stringWidth(text) / 2, y);
        }
    }

    private static final class ComparePanel extends JPanel {
        private final Window window;
        private final JTextField arrival = new JTextField(), service = new JTextField(), servers = new JTextField("3"),
                capacity = new JTextField("10"), duration = new JTextField(), warmup = new JTextField(),
                repeats = new JTextField("12"), seed = new JTextField();
        private final JLabel status = View.muted("Configura un horizonte y ejecuta los cuatro modelos.");
        private final JTextArea results = View.paragraph("Las mejores alternativas dependen de la métrica seleccionada.");
        private final JComboBox<Comparison.Metric> metric = View.combo(Comparison.Metric.values());
        private final JTable table = View.table(), all = View.table();
        private final PlotPanel chart = Charts.panel(Charts.comparison(List.of(), Comparison.Metric.WAIT));
        private final JButton execute, cancel;
        private List<Comparison.Row> rows = List.of();
        private SwingWorker<List<Comparison.Row>, Void> task;
        private final JProgressBar progress = new JProgressBar(0, 100);

        ComparePanel(Window window, Config current) {
            super(new BorderLayout());
            this.window = window;
            setOpaque(false);
            var body = View.column();
            var inputs = View.column();
            View.add(inputs, View.section("Diseño del experimento"), 10);
            var fields = new JPanel(new GridLayout(0, 4, 13, 10));
            fields.setOpaque(false);
            ConfigForm.field(fields, "Llegadas λ · clientes/h", arrival);
            ConfigForm.field(fields, "Servicio μ · clientes/h", service);
            ConfigForm.field(fields, "Estaciones multicanal c", servers);
            ConfigForm.field(fields, "Capacidad limitada K", capacity);
            ConfigForm.field(fields, "Duración · min", duration);
            ConfigForm.field(fields, "Calentamiento · min", warmup);
            ConfigForm.field(fields, "Repeticiones independientes", repeats);
            ConfigForm.field(fields, "Semilla inicial", seed);
            View.add(inputs, fields, 10);
            load(current);
            execute = View.button("Comparar cuatro modelos", true, this::start);
            cancel = View.button("Cancelar", false, () -> { if (task != null) task.cancel(true); });
            cancel.setEnabled(false);
            progress.setPreferredSize(new Dimension(125, 19));
            progress.setStringPainted(true);
            View.add(inputs, View.row(execute, cancel, View.button("Usar configuración actual", false, () -> load(window.config())),
                    progress), 9);
            View.add(inputs, status, 0);
            View.add(body, View.card(inputs), 11);

            var output = View.panel();
            metric.setSelectedItem(Comparison.Metric.WAIT);
            metric.addActionListener(e -> render());
            output.add(View.row(View.muted("Indicador"), metric, View.button("Exportar tabla CSV", false, this::export),
                    View.button("Exportar gráfica PNG", false, () -> {
                        if (rows.isEmpty()) window.notice("Ejecuta el comparador para generar una gráfica.");
                        else {
                            var data = rows;
                            var selected = (Comparison.Metric) metric.getSelectedItem();
                            window.export("png", "comparador", f -> Exports.png(f, Charts.comparison(data, selected)));
                        }
                    })), BorderLayout.NORTH);
            var tabs = new JTabbedPane();
            var graphic = View.panel();
            chart.setPreferredSize(new Dimension(800, 264));
            graphic.add(chart);
            graphic.add(View.tableScroll(table, 153), BorderLayout.SOUTH);
            tabs.addTab("Gráfica e intervalo del 95 %", graphic);
            tabs.addTab("Todos los indicadores", View.tableScroll(all, 340));
            output.add(tabs);
            results.setRows(2);
            output.add(results, BorderLayout.SOUTH);
            View.add(body, View.card(output), 11);
            View.add(body, View.card(View.paragraph("Las cuatro alternativas usan FIFO. Cada repetición tiene su propia semilla y comparte llegadas y requisitos de servicio entre modelos. Más estaciones pueden reducir la espera y la utilización por estación. Un cupo finito puede reducir la fila a cambio de rechazos.")), 0);
            add(View.scroll(body));
        }

        void load(Config c) {
            arrival.setText(Double.toString(c.arrival()));
            service.setText(Double.toString(c.service()));
            if (c.model().multiple()) servers.setText(Integer.toString(c.servers()));
            if (c.model().finite()) capacity.setText(Integer.toString(c.capacity()));
            duration.setText(Double.toString(c.duration()));
            warmup.setText(Double.toString(c.warmup()));
            seed.setText(Long.toString(c.seed()));
        }

        private void start() {
            try {
                int c = ConfigForm.integer(servers);
                int k = ConfigForm.integer(capacity);
                int n = ConfigForm.integer(repeats);
                Config basis = new Config("Comparación", Model.MMCK, Discipline.FIFO,
                        ConfigForm.numeric(arrival), ConfigForm.numeric(service), c, k, ConfigForm.numeric(duration),
                        ConfigForm.numeric(warmup), Long.parseLong(seed.getText().strip()), 1, 20, 50, 30);
                execute.setEnabled(false);
                cancel.setEnabled(true);
                progress.setValue(0);
                status.setForeground(View.muted());
                status.setText("Ejecutando " + (n * 4L) + " corridas…");
                task = new SwingWorker<>() {
                    @Override protected List<Comparison.Row> doInBackground() {
                        return Comparison.execute(basis, c, k, n, this::setProgress);
                    }
                    @Override protected void done() {
                        try {
                            rows = get();
                            render();
                            status.setText(n + " repeticiones por modelo · Intervalos t de Student del 95 % con al menos dos observaciones.");
                        } catch (CancellationException ex) {
                            status.setText("Comparación cancelada.");
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        } catch (ExecutionException ex) {
                            status.setForeground(View.RED);
                            status.setText(ex.getCause().getMessage());
                        } finally {
                            execute.setEnabled(true);
                            cancel.setEnabled(false);
                            task = null;
                        }
                    }
                };
                task.addPropertyChangeListener(e -> {
                    if ("progress".equals(e.getPropertyName())) progress.setValue((Integer) e.getNewValue());
                });
                task.execute();
            } catch (IllegalArgumentException ex) {
                status.setForeground(View.RED);
                status.setText(ex instanceof NumberFormatException ? "Revisa los números y la semilla." : ex.getMessage());
            }
        }

        private void render() {
            Comparison.Metric m = (Comparison.Metric) metric.getSelectedItem();
            chart.setChart(Charts.comparison(rows, m));
            if (rows.isEmpty()) return;
            List<Object[]> data = rows.stream().map(row -> {
                var e = row.estimates().get(m);
                double exact = m.theoretical(row.theory());
                double diff = Math.abs(e.mean() - exact);
                return new Object[]{row.model(), e.n(), e.mean(), e.sd(), e.low(), e.high(), exact, diff,
                        exact == 0 ? Double.NaN : 100 * diff / Math.abs(exact)};
            }).toList();
            View.fillTable(table, Tables.list(new String[]{"Modelo", "n", "Media", "Desv. estándar", "IC 95 % inf.",
                    "IC 95 % sup.", "Teoría", "Error abs.", "Error rel. (%)"}, data));
            View.fillTable(all, fullTable(rows));
            results.setText("Menor espera: " + best(Comparison.Metric.WAIT, true) + "  ·  Más atenciones completas: " + best(Comparison.Metric.COMPLETED, false)
                    + "  ·  Mayor rechazo: " + best(Comparison.Metric.REJECTED, false) + "  ·  Mayor ocupación: " + best(Comparison.Metric.UTILIZATION, false)
                    + "\nMayor capacidad nominal: " + Tables.shortNumber(rows.get(1).theory().config().servers()
                    * rows.get(1).theory().config().service()) + " clientes/h en M/M/c y M/M/c/K.");
        }

        private String best(Comparison.Metric m, boolean ascending) {
            var valid = rows.stream().filter(r -> Double.isFinite(r.estimates().get(m).mean())).toList();
            Comparator<Comparison.Row> comparator = Comparator.comparingDouble(r -> r.estimates().get(m).mean());
            var best = valid.stream().min(ascending ? comparator : comparator.reversed()).orElse(null);
            if (best == null) return "N/D";
            double value = best.estimates().get(m).mean();
            return valid.stream().filter(row -> Math.abs(row.estimates().get(m).mean() - value) <= 1e-10)
                    .map(row -> row.model().toString()).collect(java.util.stream.Collectors.joining(", "));
        }

        static Tables.Data fullTable(List<Comparison.Row> rows) {
            Comparison.Metric[] metrics = Comparison.Metric.values();
            return new Tables.Data(new String[]{"Modelo", "Indicador", "Unidad", "Experimental", "Teórico", "Desv.",
                    "IC 95 % inferior", "IC 95 % superior", "Repeticiones"}, rows.size() * metrics.length, i -> {
                        var row = rows.get(i / metrics.length);
                        var m = metrics[i % metrics.length];
                        var e = row.estimates().get(m);
                        return new Object[]{row.model(), m.label, m.units, e.mean(), m.theoretical(row.theory()),
                                e.sd(), e.low(), e.high(), e.n()};
                    });
        }

        List<Comparison.Row> rows() { return rows; }

        private void export() {
            if (rows.isEmpty()) window.notice("Ejecuta el comparador antes de exportar.");
            else {
                var data = fullTable(rows);
                window.export("csv", "comparacion-modelos", f -> Exports.csv(f, data));
            }
        }
    }

    private static final class ConfigForm extends JPanel {
        static final Double[] SPEEDS = {.25, .5, 1.0, 2.0, 5.0, 10.0, 50.0};
        private final JTextField name = new JTextField();
        private final JComboBox<Model> model = View.combo(Model.values());
        private final JComboBox<Discipline> discipline = View.combo(Discipline.values());
        private final JTextField arrival = new JTextField(), service = new JTextField(), servers = new JTextField(),
                capacity = new JTextField(), duration = new JTextField(), warmup = new JTextField(), seed = new JTextField(),
                high = new JTextField(), medium = new JTextField(), low = new JTextField();
        private final JComboBox<Double> speed = View.combo(SPEEDS);
        private final JLabel notice = View.muted(" ");

        ConfigForm(Config start, Consumer<Config> applied, Consumer<Config> run) {
            super(new BorderLayout());
            setOpaque(false);
            var stack = View.column();
            var presets = new JComboBox<>(new String[]{"Apertura tranquila", "Operación normal", "Hora de la cena",
                    "Cocina saturada", "Local con cupo limitado", "Cocina con varias estaciones", "Ejemplo académico M/M/1"});
            presets.setSelectedIndex(1);
            var presetLine = View.panel();
            presetLine.add(View.row(View.section("Escenario preconfigurado"), presets,
                    View.button("Cargar escenario", false, () -> load(preset(presets.getSelectedIndex())))));
            View.add(stack, View.card(presetLine), 13);

            var form = View.column();
            View.add(form, View.section("Modelo y parámetros"), 12);
            var layout = new JPanel(new GridLayout(0, 3, 15, 10));
            layout.setOpaque(false);
            field(layout, "Nombre del experimento", name);
            field(layout, "Modelo de Kendall", model);
            field(layout, "Disciplina de atención", discipline);
            field(layout, "Llegadas λ · clientes/h", arrival);
            field(layout, "Servicio μ · clientes/h por servidor", service);
            field(layout, "Estaciones c", servers);
            field(layout, "Capacidad K · clientes dentro", capacity);
            field(layout, "Duración · minutos", duration);
            field(layout, "Calentamiento · minutos", warmup);
            field(layout, "Semilla aleatoria", seed);
            field(layout, "Velocidad de animación ×", speed);
            field(layout, "Prioridades · alta / media / baja (%)", View.row(high, medium, low));
            high.setColumns(3);
            medium.setColumns(3);
            low.setColumns(3);
            View.add(form, layout, 14);
            View.add(form, notice, 13);
            View.add(form, View.row(View.button("Aplicar configuración", false, () -> submit(applied)),
                    View.button("Iniciar simulación", true, () -> submit(run))), 0);
            View.add(stack, View.card(form), 13);
            View.add(stack, View.card(View.paragraph("La capacidad K cuenta a quienes esperan y a quienes están en servicio. El calentamiento conserva el estado del local e inicia la ventana de observación más tarde. Las disciplinas son no expropiativas.")), 0);
            add(View.scroll(stack));
            model.addActionListener(e -> sync());
            discipline.addActionListener(e -> sync());
            load(start);
        }

        static void field(JPanel layout, String label, JComponent control) {
            JPanel group = View.panel();
            group.add(View.muted(label), BorderLayout.NORTH);
            group.add(control, BorderLayout.CENTER);
            if (group.getComponent(0) instanceof JLabel text) text.setLabelFor(control);
            control.getAccessibleContext().setAccessibleName(label);
            layout.add(group);
        }

        void load(Config c) {
            name.setText(c.name());
            model.setSelectedItem(c.model());
            discipline.setSelectedItem(c.discipline());
            arrival.setText(Double.toString(c.arrival()));
            service.setText(Double.toString(c.service()));
            servers.setText(Integer.toString(c.model().multiple() ? c.servers() : 3));
            capacity.setText(Integer.toString(c.model().finite() ? c.capacity() : 10));
            duration.setText(Double.toString(c.duration()));
            warmup.setText(Double.toString(c.warmup()));
            seed.setText(Long.toString(c.seed()));
            high.setText(Integer.toString(c.high()));
            medium.setText(Integer.toString(c.medium()));
            low.setText(Integer.toString(c.low()));
            speed.setSelectedItem(c.speed());
            sync();
        }

        private void sync() {
            Model kind = (Model) model.getSelectedItem();
            Discipline rule = (Discipline) discipline.getSelectedItem();
            if (kind == null || rule == null) return;
            servers.setEnabled(kind.multiple());
            servers.setToolTipText(kind.multiple() ? "Entre 2 y 32 estaciones" : "Este modelo tiene una sola estación");
            capacity.setEnabled(kind.finite());
            capacity.setToolTipText(kind.finite() ? "K incluye fila y servicio" : "Este modelo tiene cupo ilimitado");
            for (var field : new JTextField[]{high, medium, low}) field.setEnabled(rule == Discipline.PRIORITY);
            notice.setForeground(View.muted());
            notice.setText(kind.description + "  ·  " + rule.description);
        }

        private void submit(Consumer<Config> action) {
            try {
                Model kind = (Model) model.getSelectedItem();
                Discipline rule = (Discipline) discipline.getSelectedItem();
                boolean prioritized = rule == Discipline.PRIORITY;
                Config config = new Config(name.getText(), kind, rule, numeric(arrival), numeric(service),
                        kind.multiple() ? integer(servers) : 1, kind.finite() ? integer(capacity) : 0,
                        numeric(duration), numeric(warmup), Long.parseLong(seed.getText().strip()),
                        (Double) speed.getSelectedItem(), prioritized ? integer(high) : 20,
                        prioritized ? integer(medium) : 50, prioritized ? integer(low) : 30);
                if (config.unstable()) {
                    notice.setText("ρ ≥ 1. Se puede simular, aunque la cola ilimitada carece de estado estacionario.");
                    notice.setForeground(View.ORANGE);
                }
                action.accept(config);
            } catch (NumberFormatException ex) {
                notice.setForeground(View.RED);
                notice.setText("Revisa los valores numéricos. Estaciones, K, semilla y porcentajes requieren enteros.");
            } catch (IllegalArgumentException ex) {
                notice.setForeground(View.RED);
                notice.setText(ex.getMessage());
            }
        }

        static double numeric(JTextField field) { return Double.parseDouble(field.getText().strip().replace(',', '.')); }
        static int integer(JTextField field) { return Integer.parseInt(field.getText().strip()); }

        private Config preset(int index) {
            String[] names = {"Apertura tranquila", "Operación normal", "Hora de la cena", "Cocina saturada",
                    "Local con cupo limitado", "Cocina con varias estaciones", "Ejemplo académico M/M/1"};
            Model[] models = {Model.MM1, Model.MM1, Model.MMC, Model.MM1, Model.MM1K, Model.MMCK, Model.MM1};
            double[] rates = {4, 10, 34, 25, 24, 30, 10};
            Model m = models[index];
            return new Config(names[index], m, Discipline.FIFO, rates[index], 15, m.multiple() ? 3 : 1,
                    m.finite() ? 10 : 0, 480, 0, 2026, 0.5, 20, 50, 30);
        }
    }

    private static final class Education {
        private Education() {}

        static JPanel create() {
            var content = View.column();
            lesson(content, "Cola y sistema", "La cola contiene solo a quienes esperan. El sistema contiene tanto la cola como a quienes reciben atención. Una estación presta un servicio a la vez y la fila es compartida por todas las estaciones.");
            var drawing = new JPanel() {
                @Override protected void paintComponent(Graphics paint) {
                    super.paintComponent(paint);
                    var g = (Graphics2D) paint.create();
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    String[] labels = {"Llegadas", "Cola compartida", "Estaciones", "Salidas"};
                    int stride = Math.max(1, (getWidth() - 30) / labels.length);
                    int width = Math.min(151, stride - 30);
                    for (int i = 0; i < labels.length; i++) {
                        int x = 15 + stride * i + (stride - width) / 2;
                        g.setColor(i == 0 || i == 3 ? View.softAccent() : new Color(0xE8F0EB));
                        g.fillRoundRect(x, 11, width, 49, 15, 15);
                        View.font(g, 13, true, View.ink());
                        g.drawString(labels[i], x + (width - g.getFontMetrics().stringWidth(labels[i])) / 2, 41);
                        if (i + 1 < labels.length) {
                            int start = x + width + 7, end = x + stride - 8;
                            g.setColor(View.MINT);
                            g.setStroke(new BasicStroke(2));
                            g.drawLine(start, 35, end, 35);
                            g.drawLine(end - 6, 30, end, 35);
                            g.drawLine(end - 6, 40, end, 35);
                        }
                    }
                    g.dispose();
                }
            };
            drawing.setOpaque(false);
            drawing.setPreferredSize(new Dimension(650, 71));
            drawing.getAccessibleContext().setAccessibleName("Llegadas, cola compartida, estaciones y salidas");
            View.add(content, View.card(drawing, 5), 11);
            lesson(content, "Notación de Kendall", "M/M/c/K identifica llegadas Poisson, servicios exponenciales, c estaciones y una capacidad total K. Al omitir K, la cola es ilimitada.");
            var models = View.table();
            View.fillTable(models, Tables.list(new String[]{"Modelo", "Estaciones", "Capacidad", "Comportamiento"}, List.of(
                    new Object[]{"M/M/1", "Una", "Ilimitada", "Todas las llegadas se admiten"},
                    new Object[]{"M/M/c", "Dos o más", "Ilimitada", "Una fila compartida"},
                    new Object[]{"M/M/1/K", "Una", "K", "Se rechaza al alcanzar K"},
                    new Object[]{"M/M/c/K", "Dos o más", "K", "Fila compartida con bloqueo al alcanzar K"})));
            View.add(content, View.card(View.tableScroll(models, 153)), 11);
            lesson(content, "Poisson y exponencial", "Durante t horas, las llegadas tienen una distribución Poisson de media λt. El tiempo entre llegadas es exponencial con media 1/λ horas. El servicio por estación es exponencial con media 1/μ horas. El motor usa minutos y genera T = −ln(1 − U) / tasa por minuto.");
            lesson(content, "Orden de atención", "FIFO atiende primero al cliente que más tiempo lleva en la fila. LIFO atiende al último que se incorporó. SIRO selecciona al azar. Prioridad selecciona la clase alta, media o baja y usa FIFO dentro de cada clase. Una atención iniciada continúa hasta concluir.");
            lesson(content, "Estabilidad y ley de Little", "En un modelo ilimitado, el equilibrio requiere ρ = λ/(cμ) < 1. Los modelos de cupo finito sí admiten equilibrio con demanda superior al servicio. L = λef W y Lq = λef Wq con unidades consistentes. Para tiempos en min, usa λef en clientes/min.");
            lesson(content, "Indicadores observados", "L y Lq son medias temporales de población y fila. W y Wq son medias de permanencia y espera de clientes con atención completa. P₀ y Pₙ se estiman por la fracción de tiempo en cada estado. La utilización mide el tiempo de estación ocupado.");
            lesson(content, "Cadena de nacimiento y muerte", "La admisión cambia n → n + 1 con tasa λ cuando hay espacio. La salida cambia n → n − 1 con tasa mín(n,c)μ. En K, la tasa de nacimiento es cero. Los rechazos y el paso de la fila a la estación conservan n.");
            lesson(content, "Ejemplo académico", "M/M/1 con λ = 10 clientes/h y μ = 15 clientes/h. Utilización 66.6667 %, P₀ = 1/3, L = 2, Lq = 4/3, W = 12 min, Wq = 8 min y servicio medio = 4 min.");
            lesson(content, "Referencias", "Apunte ok Teoría de Líneas de Espera. Hillier y Lieberman, Introducción a la investigación de operaciones. Taha, Investigación de operaciones. Winston, Investigación de operaciones: aplicaciones y algoritmos.");
            var area = View.panel();
            area.add(View.scroll(content));
            return area;
        }

        private static void lesson(JPanel parent, String title, String text) {
            var card = View.panel();
            card.add(View.section(title), BorderLayout.NORTH);
            card.add(View.paragraph(text));
            View.add(parent, View.card(card), 11);
        }
    }

    private static final class LivePanel extends JPanel {
        private final Pizzeria room;
        private final JLabel status = View.section("Listo para iniciar");
        private final JLabel active = View.hint(" ");
        private final JLabel remaining = View.hint(" ");
        private final JLabel last = View.hint(" ");
        private final JLabel next = View.hint(" ");
        private final JLabel warning = View.hint(" ");
        private final JLabel[] values = {View.value("0"), View.value("0"), View.value("0"), View.value("N/D"), View.value("N/D")};
        private final JLabel count = View.hint(" ");
        private final JLabel queueHint = View.hint(" ");
        private final JProgressBar progress = new JProgressBar(0, 1000);
        private final JButton start, pause, reset, stop, step, rapid, cancel;
        private final JComboBox<Double> speed = View.combo(ConfigForm.SPEEDS);
        private final JComboBox<String> stationPage = new JComboBox<>();
        private final JPanel eventBody = View.column();
        private List<Run.Log> eventList = List.of();
        private int lastStationCount = -1;
        private boolean updating;

        LivePanel(Window window) {
            super(new BorderLayout());
            setOpaque(false);
            room = new Pizzeria(window::inspectClient, window::inspectDesk);
            var stack = View.column();

            start = View.button("Iniciar", true, window::start);
            start.setIcon(Brand.nav("live", View.WHITE));
            pause = View.button("Pausar", false, window::togglePause);
            reset = View.button("Reiniciar", false, window::reset);
            stop = View.button("Finalizar", false, window::finish);
            step = View.button("Siguiente evento", false, window::step);
            rapid = View.button("Ejecutar rápido", false, window::fast);
            cancel = View.button("Cancelar avance", false, window::cancelFast);
            speed.setToolTipText("En 1×, un segundo real representa aproximadamente 2 minutos simulados; en 0.5×, 1 minuto.");
            speed.getAccessibleContext().setAccessibleName("Velocidad de la simulación");
            speed.addActionListener(e -> {
                if (!updating) window.speed((Double) speed.getSelectedItem());
            });
            var toolbar = View.row(start, pause, step, rapid, reset, stop, cancel, View.hint("Velocidad ×"), speed);
            toolbar.setMaximumSize(new Dimension(Integer.MAX_VALUE, toolbar.getPreferredSize().height));
            View.add(stack, toolbar, 7);

            var ribbon = new JPanel(new GridLayout(1, 3, 14, 0));
            ribbon.setOpaque(false);
            var statusColumn = View.column();
            View.add(statusColumn, status, 3);
            View.add(statusColumn, active, 0);
            ribbon.add(statusColumn);
            var progressColumn = View.column();
            progress.setPreferredSize(new Dimension(215, 15));
            progress.setMaximumSize(new Dimension(Integer.MAX_VALUE, 15));
            progress.setStringPainted(true);
            progress.setString("0 %");
            progress.setBorderPainted(false);
            progress.setForeground(View.accent());
            progress.getAccessibleContext().setAccessibleName("Avance de la corrida");
            progress.setUI(new javax.swing.plaf.basic.BasicProgressBarUI() {
                @Override protected void paintDeterminate(Graphics graphics, JComponent component) {
                    var g = (Graphics2D) graphics.create();
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    int w = progress.getWidth(), h = progress.getHeight();
                    g.setColor(View.softAccent());
                    g.fillRoundRect(0, 0, w, h, 9, 9);
                    int value = (int) Math.round(w * progress.getPercentComplete());
                    g.setColor(new Color(0x5F724C));
                    g.fillRoundRect(0, 0, value, h, 9, 9);
                    View.font(g, 10, true, value > w / 2 + 14 ? View.WHITE : View.ink());
                    String label = progress.getString();
                    g.drawString(label, (w - g.getFontMetrics().stringWidth(label)) / 2,
                            (h + g.getFontMetrics().getAscent() - g.getFontMetrics().getDescent()) / 2);
                    g.dispose();
                }
            });
            View.add(progressColumn, progress, 4);
            View.add(progressColumn, remaining, 0);
            ribbon.add(progressColumn);
            var events = View.column();
            View.add(events, last, 3);
            View.add(events, next, 0);
            ribbon.add(events);
            var shift = View.card(ribbon, 8);
            shift.setMaximumSize(new Dimension(Integer.MAX_VALUE, shift.getPreferredSize().height));
            View.add(stack, shift, 8);
            warning.setForeground(View.ORANGE);
            warning.setVisible(false);
            View.add(stack, warning, 0);

            var totals = new JPanel(new GridLayout(1, 5, 8, 0));
            totals.setOpaque(false);
            String[] names = {"En el local", "En la fila", "Entregados", "Espera media", "Ocupación"};
            String[] icons = {"order", "queue", "check", "time", "heat"};
            String[] units = {"personas ahora", "personas esperando", "pedidos completos", "min · Wq", "tiempo de preparación"};
            for (int i = 0; i < names.length; i++) totals.add(metric(names[i], values[i], units[i], icons[i]));
            totals.setMaximumSize(new Dimension(Integer.MAX_VALUE, totals.getPreferredSize().height));
            View.add(stack, totals, 10);

            var plan = View.panel();
            var planHeader = View.panel();
            planHeader.add(View.heading("Forno en vivo"), BorderLayout.WEST);
            stationPage.setVisible(false);
            stationPage.setToolTipText("Selecciona qué estaciones de cocina quieres ver.");
            stationPage.addActionListener(e -> {
                if (!updating && stationPage.getSelectedIndex() >= 0) room.page(stationPage.getSelectedIndex());
            });
            planHeader.add(View.row(View.chip("Libre", View.MINT), View.chip("Preparando", View.RED), stationPage), BorderLayout.EAST);
            plan.add(planHeader, BorderLayout.NORTH);
            plan.add(room);
            var flow = View.row(
                    View.chip("1 · ENTRADA", View.MINT), View.label("→", 14, Font.BOLD, View.accent()),
                    View.chip("2 · FILA", View.SAGE), View.label("→", 14, Font.BOLD, View.accent()),
                    View.chip("3 · PREPARACIÓN", View.RED), View.label("→", 14, Font.BOLD, View.accent()),
                    View.chip("4 · ENTREGA", View.MINT));
            flow.setBorder(new EmptyBorder(5, 0, 2, 0));
            var planFooter = View.column();
            View.add(planFooter, flow, 4);
            View.add(planFooter, queueHint, 0);
            plan.add(planFooter, BorderLayout.SOUTH);
            var center = View.panel();
            center.add(View.card(plan, 10));
            var activity = View.panel();
            var activityHeader = View.column();
            View.add(activityHeader, View.heading("Pedidos"), 2);
            View.add(activityHeader, count, 3);
            activity.add(activityHeader, BorderLayout.NORTH);
            var feed = View.scroll(eventBody);
            feed.setPreferredSize(new Dimension(209, 184));
            activity.add(feed);
            activity.add(View.button("Abrir bitácora", false, window::openEvents), BorderLayout.SOUTH);
            var sidebar = View.card(activity, 11);
            sidebar.setPreferredSize(new Dimension(218, 288));
            center.add(sidebar, BorderLayout.EAST);
            View.add(stack, center, 0);
            add(View.scroll(stack));
        }

        private JPanel metric(String label, JLabel value, String unit, String icon) {
            var panel = View.panel();
            var info = View.column();
            View.add(info, View.hint(label), 1);
            View.add(info, value, 1);
            var suffix = View.label(unit, 11, Font.PLAIN, View.muted());
            View.add(info, suffix, 0);
            panel.add(info);
            var graphic = new JLabel(Brand.nav(icon, View.accent()));
            graphic.setVerticalAlignment(SwingConstants.TOP);
            graphic.setBorder(new EmptyBorder(4, 2, 0, 1));
            panel.add(graphic, BorderLayout.EAST);
            return View.card(panel, 8);
        }

        void stopAnimation() { room.stopAnimation(); }

        void clearRoom() {
            room.reset();
            eventList = List.of();
            eventBody.removeAll();
        }

        void refresh(Engine.Live frame, Config config, Window.Mode mode, double selectedSpeed, int fastPercent) {
            boolean working = mode == Window.Mode.FAST;
            boolean running = mode == Window.Mode.RUNNING;
            updating = true;
            status.setText(switch (mode) {
                case READY -> "Listo para iniciar";
                case RUNNING -> "Servicio en marcha";
                case PAUSED -> "En pausa";
                case FAST -> "Ejecutando sin animación";
                case DONE -> "Experimento finalizado";
            });
            active.setText(config.model() + "  ·  " + config.discipline() + "  ·  " + config.name());
            active.setToolTipText(active.getText());
            queueHint.setText(switch (config.discipline()) {
                case FIFO -> "FIFO: 1 es el pedido que lleva más tiempo esperando.";
                case LIFO -> "LIFO: 1 es el pedido más reciente y será el siguiente en pasar.";
                case PRIORITY -> "Prioridad: 1 tiene la prioridad más alta; dentro de cada nivel se usa FIFO.";
                case SIRO -> "Aleatoria: no hay posiciones fijas; cualquier pedido puede pasar.";
            });
            warning.setVisible(config.unstable());
            warning.setText("ρ ≥ 1. El modelo ilimitado carece de estado estacionario.");
            start.setEnabled(mode == Window.Mode.READY);
            pause.setEnabled(running || mode == Window.Mode.PAUSED);
            pause.setText(mode == Window.Mode.PAUSED ? "Reanudar" : "Pausar");
            reset.setEnabled(mode != Window.Mode.READY && !working);
            stop.setEnabled((running || mode == Window.Mode.PAUSED) && !working);
            step.setEnabled(mode == Window.Mode.READY || mode == Window.Mode.PAUSED);
            rapid.setEnabled(mode != Window.Mode.DONE && !working);
            cancel.setVisible(working);
            speed.setEnabled(!working);
            speed.setSelectedItem(selectedSpeed);
            int stations = config.servers();
            int pages = (stations + 7) / 8;
            if (stations != lastStationCount) {
                lastStationCount = stations;
                stationPage.removeAllItems();
                for (int i = 0; i < pages; i++) stationPage.addItem("Estaciones " + (8 * i + 1) + "–" + Math.min(stations, 8 * (i + 1)));
                stationPage.setSelectedIndex(0);
                room.page(0);
            }
            stationPage.setVisible(pages > 1);
            updating = false;
            if (frame == null) {
                room.idleStations(stations);
                remaining.setText("Restante · " + Tables.clock(config.duration()));
                progress.setValue(0);
                progress.setString("0 %");
                last.setText("Último evento · —");
                next.setText("Siguiente · —");
                count.setText("Sin pedidos");
                for (int i = 0; i < values.length; i++) values[i].setText(i < 3 ? "0" : "N/D");
                if (eventBody.getComponentCount() == 0)
                    View.add(eventBody, View.paragraph("Los pedidos aparecerán al iniciar la simulación."), 0);
                return;
            }
            var s = frame.summary();
            remaining.setText("Restante · " + Tables.clock(Math.max(0, config.duration() - s.time())));
            int fraction = working ? fastPercent * 10 : (int) (1000 * s.time() / config.duration());
            progress.setValue(fraction);
            progress.setString((fraction / 10) + " %");
            last.setText("Último · " + (frame.recent().isEmpty() ? "—" : display(frame.recent().get(frame.recent().size() - 1))));
            next.setText("Siguiente · " + frame.next());
            count.setText(s.waiting() + " en fila · " + s.busy() + " en preparación");
            values[0].setText(Integer.toString(s.present()));
            values[1].setText(Integer.toString(s.waiting()));
            values[2].setText(Integer.toString(s.completed()));
            values[3].setText(Tables.shortNumber(s.waitTimes().mean()));
            values[4].setText(Tables.percent(s.utilization()));
            room.update(frame, selectedSpeed, working);
            if (!eventList.equals(frame.recent())) refreshEvents(frame.recent());
        }

        private static String display(Run.Log event) {
            return switch (event.kind()) {
                case BIRTH -> "Pedido admitido";
                case START -> "En preparación";
                case FINISH -> "Preparación terminada";
                case DEATH -> "Pedido entregado";
                case REJECTION -> "Cupo lleno";
                case ARRIVAL -> "Llegada";
                default -> event.detail();
            };
        }

        private void refreshEvents(List<Run.Log> events) {
            eventList = events;
            eventBody.removeAll();
            int shown = 0;
            for (int i = events.size() - 1; i >= 0 && shown < 12; i--) {
                var e = events.get(i);
                if (e.kind() == Run.Kind.ARRIVAL || e.kind() == Run.Kind.FINISH) continue;
                var labels = View.column();
                labels.setBorder(new EmptyBorder(3, 5, 5, 4));
                String client = e.client() == 0 ? "" : " · C-%03d".formatted(e.client());
                var primary = View.label(display(e) + client, 12, Font.BOLD, View.ink());
                primary.setIcon(Brand.dot(e.kind() == Run.Kind.DEATH ? View.MINT : View.eventColor(e.kind())));
                primary.setIconTextGap(6);
                View.add(labels, primary, 3);
                String detail = e.server() > 0 ? " · E" + e.server()
                        : e.kind() == Run.Kind.REJECTION ? " · Rechazado" : "";
                View.add(labels, View.label(Tables.clock(e.time()) + detail, 11, Font.PLAIN, View.muted()), 0);
                var row = View.card(labels, 2);
                row.setToolTipText(e.detail());
                row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 49));
                View.add(eventBody, row, 4);
                shown++;
            }
            eventBody.revalidate();
            eventBody.repaint();
        }
    }

    /** Escena a escala de la pizzería. El movimiento es puramente visual. */
    private static final class Pizzeria extends JPanel {
        private static final int WIDTH = 1050;
        private static final int HEIGHT = 420;
        private static final int DARK = 0x372824;
        private static final int PARCHMENT = 0xFFF3DA;
        private static final int RED = 0xA03E2F;
        private static final int GREEN = 0x355A43;
        private static final int GOLD = 0xE8AE55;
        private static final double ENTRANCE_X = 80;
        private static final double ENTRANCE_Y = 377;
        private static final int[] CLOTHES = {0xC77542, 0x63877E, 0x87576A, 0x4D628F, 0x788454, 0xA75846, 0xB18C53};
        private static final int[] SKIN = {0xEDD0A6, 0xCC8D68, 0xA87551, 0xF1B893, 0x98674D};
        private static final int[] HAIR = {0x4B3430, 0x744A32, 0x2B2929, 0x9E673E};
        private final Map<Long, Sprite> sprites = new LinkedHashMap<>();
        private final Map<Integer, Rectangle2D> counters = new LinkedHashMap<>();
        private final BiConsumer<Long, Run.Status> inspectClient;
        private final IntConsumer inspectStation;
        private final BufferedImage room;
        private Engine.Live live;
        private int idleStations = 1, stationPage, hoverStation;
        private double playback = 0.5, pixelsPerSecond = 70;
        private long lastAttempt, lastDelivery, lastPaint, hoverVisitor;
        private int lastVisualEventCursor;
        private double scale = 1, originX, originY;
        private boolean compact;
        private final Timer animationTimer = new Timer(40, e -> {
            long now = System.nanoTime();
            sprites.values().removeIf(s -> s.until > 0 && s.until < now);
            if (sprites.values().stream().anyMatch(s -> s.arriving || s.pendingDeparture || s.leaving || s.rejected || s.moving)) repaint();
        });

        private static final class Sprite {
            double x = ENTRANCE_X, y = ENTRANCE_Y, targetX, targetY;
            long until;
            int stage, queuePosition;
            boolean arriving, rejected, pendingDeparture, leaving, moving;
            long serviceVisualUntil;
            Run.Client client;
        }

        Pizzeria(BiConsumer<Long, Run.Status> inspectClient, IntConsumer inspectStation) {
            this.inspectClient = inspectClient;
            this.inspectStation = inspectStation;
            this.room = makeRoom();
            setOpaque(false);
            setPreferredSize(new Dimension(810, 310));
            setMinimumSize(new Dimension(400, 240));
            getAccessibleContext().setAccessibleName("Plano de la pizzería con horno, fila, estaciones y recogida");
            setToolTipText("Selecciona un pedido o una estación de preparación.");
            var mouse = new MouseAdapter() {
                @Override public void mouseMoved(MouseEvent e) {
                    findAt(e);
                    setCursor(Cursor.getPredefinedCursor(hoverVisitor > 0 || hoverStation > 0
                            ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
                    repaint();
                }
                @Override public void mouseExited(MouseEvent e) {
                    hoverVisitor = 0;
                    hoverStation = 0;
                    repaint();
                }
                @Override public void mouseClicked(MouseEvent e) {
                    findAt(e);
                    if (hoverVisitor > 0) {
                        Sprite s = sprites.get(hoverVisitor);
                        if (s == null) return;
                        Run.Status display = s.rejected ? Run.Status.REJECTED
                                : s.leaving ? Run.Status.LEAVING : s.arriving ? Run.Status.ARRIVING : null;
                        inspectClient.accept(hoverVisitor, display);
                    } else if (hoverStation > 0) inspectStation.accept(hoverStation);
                }
            };
            addMouseListener(mouse);
            addMouseMotionListener(mouse);
            animationTimer.start();
        }

        private void findAt(MouseEvent event) {
            double x = (event.getX() - originX) / scale, y = (event.getY() - originY) / scale;
            hoverVisitor = 0;
            hoverStation = 0;
            for (var entry : sprites.entrySet()) {
                Sprite s = entry.getValue();
                if (Math.abs(s.x - x) < 21 && y >= s.y - 45 && y < s.y + 10) hoverVisitor = entry.getKey();
            }
            if (hoverVisitor == 0) {
                for (var entry : counters.entrySet())
                    if (entry.getValue().contains(x, y)) { hoverStation = entry.getKey(); break; }
            }
        }

        @Override public String getToolTipText(MouseEvent event) {
            findAt(event);
            if (hoverVisitor > 0) {
                var s = sprites.get(hoverVisitor);
                String status = s.rejected ? "Cupo lleno" : s.leaving ? "Entregado" :
                        s.arriving ? "Llegando" : s.client != null && s.client.server() > 0 ? "En preparación" : "En fila";
                return "Pedido " + ticket(hoverVisitor) + " · " + status;
            }
            if (hoverStation > 0) {
                Run.Server station = live == null ? null : live.servers().get(hoverStation - 1);
                String info = station == null || station.client() == 0 ? "Libre" : "Preparando " + ticket(station.client());
                return "Estación " + hoverStation + " · " + info;
            }
            return null;
        }

        @Override public Dimension getPreferredSize() {
            var window = getTopLevelAncestor();
            if (window == null) return super.getPreferredSize();
            int height = Math.max(282, Math.min(540, window.getHeight() - 420));
            return new Dimension(810, height);
        }

        void page(int page) {
            if (stationPage == page) return;
            stationPage = page;
            hoverStation = 0;
            if (live != null) update(live, playback, compact);
            else repaint();
        }

        void idleStations(int total) {
            idleStations = total;
            repaint();
        }

        void stopAnimation() { animationTimer.stop(); }

        void reset() {
            sprites.clear();
            live = null;
            stationPage = 0;
            lastAttempt = 0;
            lastDelivery = 0;
            lastVisualEventCursor = 0;
            hoverStation = 0;
            hoverVisitor = 0;
            counters.clear();
            repaint();
        }

        void update(Engine.Live frame, double playback, boolean fast) {
            live = frame;
            this.playback = playback;
            compact = fast;
            pixelsPerSecond = 100 * Math.sqrt(Math.max(0.25, playback));
            if (fast) sprites.clear();
            long now = System.nanoTime();
            int visibleCount = Math.min(12, frame.waiting().size());
            var visible = new HashSet<Long>();
            for (int position = 0; position < visibleCount; position++) {
                Run.Client c = frame.waiting().get(position);
                double x = position < 6 ? 706 - position * 79 : 311 + (position - 6) * 79;
                double y = position < 6 ? 315 : 371;
                int placeInLine = frame.config().discipline() == Discipline.SIRO ? 0 : position + 1;
                place(c, x, y, fast, placeInLine);
                visible.add(c.id());
            }
            int first = stationPage * 8 + 1;
            int count = Math.min(8, frame.config().servers() - first + 1);
            for (Run.Client c : frame.active()) {
                if (c.server() >= first && c.server() < first + count) {
                    place(c, stationX(c.server() - first, count), 231, fast, 0);
                    visible.add(c.id());
                }
            }
            for (Run.Log event : frame.recent())
                if (event.kind() == Run.Kind.DEATH) lastDelivery = event.client();
            if (fast) {
                lastVisualEventCursor = frame.eventCursor();
            } else if (frame.eventCursor() > lastVisualEventCursor) {
                for (Run.Log event : frame.animationEvents()) {
                    if (event.server() < first || event.server() >= first + count) continue;
                    double stationX = stationX(event.server() - first, count);
                    if (event.kind() == Run.Kind.START) {
                        Sprite s = sprites.get(event.client());
                        if (s == null) {
                            s = new Sprite();
                            s.arriving = true;
                            sprites.put(event.client(), s);
                        }
                        s.targetX = stationX;
                        s.targetY = 231;
                        s.queuePosition = 0;
                        s.pendingDeparture = false;
                        s.leaving = false;
                    } else if (event.kind() == Run.Kind.DEATH) {
                        Sprite s = sprites.get(event.client());
                        if (s == null) {
                            s = new Sprite();
                            s.x = stationX;
                            s.y = 231;
                            sprites.put(event.client(), s);
                        }
                        s.targetX = stationX;
                        s.targetY = 231;
                        s.queuePosition = 0;
                        s.pendingDeparture = true;
                        s.serviceVisualUntil = 0;
                    }
                }
                lastVisualEventCursor = frame.eventCursor();
            }
            var hidden = new ArrayList<Long>();
            for (var entry : sprites.entrySet()) {
                Sprite s = entry.getValue();
                long id = entry.getKey();
                if (!visible.contains(id) && !s.pendingDeparture && !s.leaving && s.until == 0) hidden.add(id);
            }
            hidden.forEach(sprites::remove);
            boolean rejectionInView = sprites.values().stream().anyMatch(sprite -> sprite.rejected && sprite.until > now);
            if (!fast && !rejectionInView) {
                Run.Log rejected = null;
                for (Run.Log event : frame.recent())
                    if (event.kind() == Run.Kind.REJECTION && event.client() > lastAttempt) rejected = event;
                if (rejected != null) {
                    var refused = new Sprite();
                    refused.rejected = true;
                    refused.targetX = ENTRANCE_X;
                    refused.targetY = ENTRANCE_Y;
                    refused.until = now + 2_200_000_000L;
                    sprites.put(rejected.client(), refused);
                }
            }
            lastAttempt = frame.summary().attempts();
            sprites.values().removeIf(s -> s.until > 0 && s.until < now);
            repaint();
        }

        private void place(Run.Client visitor, double x, double y, boolean fast, int queuePosition) {
            Sprite s = sprites.computeIfAbsent(visitor.id(), id -> {
                var sprite = new Sprite();
                sprite.arriving = !fast;
                return sprite;
            });
            s.client = visitor;
            s.queuePosition = queuePosition;
            s.until = 0;
            s.targetX = x;
            s.targetY = y;
            if (fast) {
                s.x = x;
                s.y = y;
            }
        }

        @Override protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            var g = (Graphics2D) graphics.create();
            smooth(g);
            scale = Math.max(.01, Math.min(getWidth() / (double) WIDTH, getHeight() / (double) HEIGHT));
            originX = (getWidth() - WIDTH * scale) / 2;
            originY = (getHeight() - HEIGHT * scale) / 2;
            g.translate(originX, originY);
            g.scale(scale, scale);
            g.drawImage(room, 0, 0, null);
            long now = System.nanoTime();
            double dt = lastPaint == 0 ? .04 : Math.min(.085, (now - lastPaint) / 1e9);
            lastPaint = now;
            double phase = now / 1e9;
            ovenFlame(g, phase);
            drawStations(g, phase);
            drawOrderBoard(g);
            for (var s : sprites.values()) advanceSprite(s, dt);
            sprites.entrySet().stream()
                    .sorted(Comparator.comparingDouble(entry -> entry.getValue().y))
                    .forEach(entry -> paintVisitor(g, entry.getKey(), entry.getValue(), phase));
            if (live != null && live.summary().waiting() > 12) {
                pill(g, 660, 243, 120, 23, GREEN, 0xFFF0D4,
                        "+" + (live.summary().waiting() - 12) + " EN FILA", 11);
            }
            g.dispose();
        }

        private void advanceSprite(Sprite p, double dt) {
            if (compact) return;
            double tx = p.targetX, ty = p.targetY;
            if (p.arriving) {
                tx = p.stage == 0 ? 191 : 241;
                ty = p.stage == 0 ? 382 : 309;
                if (Math.hypot(tx - p.x, ty - p.y) < 11) {
                    if (p.stage++ > 0) {
                        p.arriving = false;
                        tx = p.targetX;
                        ty = p.targetY;
                    }
                }
            }
            if (p.rejected) {
                double progress = Math.max(0, (p.until - System.nanoTime()) / 2.2e9);
                tx = progress > .47 ? 143 : ENTRANCE_X;
                ty = progress > .47 ? 360 : ENTRANCE_Y;
            }
            if (p.pendingDeparture && !p.arriving && !p.leaving
                    && Math.hypot(p.targetX - p.x, p.targetY - p.y) < 8) {
                long now = System.nanoTime();
                if (p.serviceVisualUntil == 0) p.serviceVisualUntil = now + 550_000_000L;
                else if (now >= p.serviceVisualUntil) {
                    p.pendingDeparture = false;
                    p.leaving = true;
                    p.stage = 0;
                }
            }
            if (p.leaving && p.stage == 0) {
                tx = 816;
                ty = 379;
                if (Math.hypot(tx - p.x, ty - p.y) < 19) p.stage = 1;
            } else if (p.leaving && p.stage == 1) {
                tx = 986;
                ty = 382;
                if (Math.hypot(tx - p.x, ty - p.y) < 10) {
                    p.stage = 2;
                    p.until = System.nanoTime() + 700_000_000L;
                }
            }
            double dx = tx - p.x, dy = ty - p.y;
            double distance = Math.hypot(dx, dy);
            p.moving = distance > 3;
            if (p.moving) {
                double fraction = Math.min(1, pixelsPerSecond * dt / distance);
                p.x += dx * fraction;
                p.y += dy * fraction;
            }
        }

        private static BufferedImage makeRoom() {
            var image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_ARGB);
            var g = image.createGraphics();
            smooth(g);
            grad(g, 0, 0, WIDTH, HEIGHT, 25, 0x5F4637, 0x352924);
            grad(g, 4, 4, WIDTH - 8, HEIGHT - 8, 22, 0xD8AA79, 0x785243);
            var clip = g.getClip();
            g.clip(new RoundRectangle2D.Double(11, 11, WIDTH - 22, HEIGHT - 22, 18, 18));
            floor(g);
            kitchenWall(g);
            oven(g);
            dining(g);
            arrivalDoor(g);
            queue(g);
            pickup(g);
            billBoard(g);
            g.setClip(clip);
            g.dispose();
            return image;
        }

        private static void kitchenWall(Graphics2D g) {
            grad(g, 11, 11, WIDTH - 22, 163, 0, 0x576D53, 0x344C3C);
            fill(g, 12, 82, WIDTH - 24, 78, 0, 0xE6DCC1);
            for (int row = 0; row < 5; row++) {
                int y = 83 + row * 16;
                for (int i = -1; i < 34; i++) {
                    int x = i * 33 + ((row % 2) * 16);
                    int tile = (row + i) % 5 == 0 ? 0xDACDAD : (row + i) % 3 == 0 ? 0xEFE4C9 : 0xE4D8BB;
                    fill(g, x, y, 31, 14, 2, tile);
                }
            }
            fill(g, 11, 13, WIDTH - 22, 8, 0, 0x293C30);
            line(g, 11, 77, WIDTH - 11, 77, 0x62765B, 2);
            fill(g, 11, 154, WIDTH - 22, 11, 0, 0x76604D);
            line(g, 11, 163, WIDTH - 11, 163, 0x604737, 2);
            shelf(g, 259, 51);
            shelf(g, 922, 51);
            grad(g, 425, 25, 420, 44, 10, 0x384B38, 0x273E2E);
            border(g, 426, 26, 418, 42, 10, 0xB29666, 1);
            line(g, 445, 47, 492, 47, 0xB28C55, 1);
            line(g, 778, 47, 825, 47, 0xB28C55, 1);
            serif(g, "C O C I N A   A B I E R T A", 635, 53, 15, 0xFFE5B3);
            grad(g, 233, 148, 779, 53, 12, 0xC39365, 0x815238);
            fill(g, 239, 168, 767, 30, 3, 0x83533B);
            for (int i = 0; i < 30; i++) {
                int x = 243 + i * 26;
                line(g, x, 173, x, 195, 0x9F6D4B, 1);
                line(g, x + 4, 175, x + 4, 194, 0x754731, 1);
            }
            line(g, 246, 199, 998, 199, 0x563B2C, 2);
        }

        private static void shelf(Graphics2D g, int x, int y) {
            fill(g, x - 28, y + 16, 95, 8, 4, 0x253C30);
            grad(g, x - 32, y + 12, 103, 8, 5, 0xC09965, 0x8D6747);
            for (int i = 0; i < 4; i++) {
                int xx = x - 20 + i * 17;
                int color = new int[]{0xD9BB89, 0xAA6944, 0x8B9867, 0xC9A175}[i];
                fill(g, xx, y - 10 + i % 2 * 3, 12, 23 - i % 2 * 3, 5, color);
                fill(g, xx + 1, y - 12 + i % 2 * 3, 10, 5, 3, 0x403428);
                fill(g, xx + 1, y + 2, 10, 6, 2, 0xEAD9AC);
            }
            plant(g, x + 59, y + 2, .53);
        }

        private static void floor(Graphics2D g) {
            grad(g, 10, 141, WIDTH - 20, HEIGHT - 140, 0, 0xC6A382, 0xE6C8A4);
            var base = g.getClip();
            g.clip(new Rectangle2D.Double(12, 164, WIDTH - 24, 245));
            for (int r = 0; r <= 9; r++) {
                int y = 164 + r * 28;
                for (int c = -1; c < 21; c++) {
                    int x = c * 60 + (r % 2) * 30;
                    var diamond = new Polygon(new int[]{x, x + 30, x + 60, x + 30},
                            new int[]{y, y - 28, y, y + 28}, 4);
                    int color = (c + r) % 3 == 0 ? 0xCA9D79 : (c + r) % 2 == 0 ? 0xEBD2AA : 0xDFC3A0;
                    g.setColor(color(color));
                    g.fill(diamond);
                    g.setColor(new Color(0x92785E42, true));
                    g.draw(diamond);
                }
            }
            var texture = new SplittableRandom(211);
            g.setColor(new Color(0x502D1819, true));
            for (int i = 0; i < 390; i++) g.fillRect(texture.nextInt(WIDTH), texture.nextInt(165, HEIGHT), 1, 1);
            g.setPaint(new GradientPaint(0, 164, new Color(0x48442619, true), 0, 216, new Color(0x00442619, true)));
            g.fillRect(12, 164, WIDTH - 24, 52);
            g.setClip(base);
        }

        private static void oven(Graphics2D g) {
            shade(g, 25, 134, 198, 56, .25);
            fill(g, 101, 19, 54, 37, 5, 0x70513E);
            for (int i = 0; i < 3; i++) line(g, 104, 24 + i * 12, 152, 24 + i * 12, 0x997555, 1);
            grad(g, 32, 49, 185, 125, 90, 0xDEA777, 0xA65B40);
            fill(g, 34, 116, 181, 37, 1, 0xB97754);
            var original = g.getClip();
            g.clip(new RoundRectangle2D.Double(32, 49, 185, 110, 85, 85));
            for (int row = 0; row < 7; row++) {
                int y = 53 + row * 15;
                line(g, 30, y, 218, y, 0xE8B888, 1);
                for (int col = 0; col < 9; col++) {
                    int xx = 31 + col * 25 + (row % 2) * 11;
                    line(g, xx, y, xx, y + 15, 0xE8B888, 1);
                }
            }
            g.setClip(original);
            grad(g, 75, 77, 99, 81, 47, 0x7A4231, 0xD28B54);
            var mouth = new RoundRectangle2D.Double(84, 85, 81, 64, 37, 37);
            g.setPaint(new GradientPaint(0, 85, color(0x29201C), 0, 151, color(0x93492E)));
            g.fill(mouth);
            line(g, 83, 149, 165, 149, 0xEAA469, 2);
            grad(g, 24, 145, 201, 29, 8, 0xAE805A, 0x634632);
            fill(g, 31, 152, 187, 5, 3, 0xDAB68A);
            serif(g, "HORNO DE LEÑA", 124, 46, 11, 0xFFE5B3);
            pizza(g, 182, 156, 13, false);
        }

        private static void ovenFlame(Graphics2D g, double phase) {
            var old = g.getClip();
            g.clip(new RoundRectangle2D.Double(84, 85, 81, 63, 37, 37));
            var flicker = new GradientPaint(0, 107, new Color(0x40FFCD64, true),
                    0, 153, new Color(0xB8F67D31, true));
            g.setPaint(flicker);
            g.fillOval(84, 100, 81, 62);
            for (int i = 0; i < 4; i++) {
                int x = 96 + 15 * i;
                double wav = Math.sin(phase * 5 + i * 1.9) * 4;
                var flame = new Path2D.Double();
                flame.moveTo(x - 5, 143);
                flame.curveTo(x - 13, 133, x + 1, 123, x - 1, 109 + wav);
                flame.curveTo(x + 13, 129, x + 14, 137, x + 6, 145);
                flame.closePath();
                g.setPaint(new GradientPaint(x, 108, color(0xFFE6A2), x, 144, color(0xDE4C22)));
                g.fill(flame);
            }
            g.setClip(old);
        }

        private static void dining(Graphics2D g) {
            shade(g, 88, 203, 118, 97, .18);
            fill(g, 94, 195, 105, 93, 24, 0xA88768);
            fill(g, 99, 199, 95, 83, 21, 0xC5AB8B);
            border(g, 103, 203, 87, 75, 20, 0xE0C6A2, 1);
            seat(g, 101, 236);
            seat(g, 180, 235);
            seat(g, 141, 268);
            shade(g, 110, 227, 69, 46, .3);
            oval(g, 111, 220, 65, 41, 0x77523E);
            g.setPaint(new GradientPaint(111, 220, color(0xE7BB7D), 172, 259, color(0xA66643)));
            g.fill(new Ellipse2D.Double(111, 216, 65, 40));
            line(g, 123, 245, 163, 245, 0x9F694A, 1);
            pizza(g, 140, 233, 11, false);
            plant(g, 154, 232, .42);
            plant(g, 218, 194, 1);
            plant(g, 213, 392, .83);
            lamp(g, 141, 211);
        }

        private static void seat(Graphics2D g, int x, int y) {
            fill(g, x - 12, y + 5, 24, 13, 5, 0x6A4F40);
            grad(g, x - 12, y + 1, 24, 14, 5, 0x8BA07B, 0x526C53);
            line(g, x - 8, y + 5, x + 8, y + 5, 0xA9B18F, 1);
        }

        private static void lamp(Graphics2D g, int x, int y) {
            g.setPaint(new RadialGradientPaint(new Point2D.Double(x, y + 14), 38,
                    new float[]{0, .72f, 1}, new Color[]{new Color(0x45FFF2AC, true),
                    new Color(0x2CFFD894, true), new Color(0x00FFD894, true)}));
            g.fillOval(x - 38, y - 23, 76, 76);
            line(g, x, y - 11, x, y - 5, 0x80644C, 2);
            fill(g, x - 12, y - 6, 24, 10, 6, 0xB47650);
            line(g, x - 9, y + 2, x + 9, y + 2, 0xF0CB8C, 2);
        }

        private static void arrivalDoor(Graphics2D g) {
            shade(g, 25, 327, 103, 77, .22);
            grad(g, 27, 317, 105, 76, 12, 0x544434, 0x3A3127);
            grad(g, 36, 328, 87, 55, 7, 0x66826A, 0x3C5D4D);
            fill(g, 46, 335, 28, 39, 4, 0xA5B7A0);
            fill(g, 84, 335, 28, 39, 4, 0xA5B7A0);
            line(g, 80, 331, 80, 380, 0x354D40, 2);
            line(g, 50, 350, 71, 338, 0xC7D1B8, 1);
            line(g, 90, 351, 109, 340, 0xC7D1B8, 1);
            for (int i = 0; i < 8; i++) {
                fill(g, 25 + i * 14, 304, 14, 18, 4, i % 2 == 0 ? 0xAC4837 : 0xF1DABB);
            }
            pill(g, 41, 385, 77, 18, 0x4F4936, PARCHMENT, "ENTRADA", 10);
        }

        private static void queue(Graphics2D g) {
            fill(g, 247, 244, 542, 146, 21, 0xF8E6CA);
            border(g, 248, 245, 540, 144, 21, 0xB99D79, 1);
            fill(g, 260, 248, 517, 13, 7, 0xE9D5AE);
            lettering(g, "FILA DE PEDIDOS", 273, 258, 10, 0x5E4935);
            line(g, 280, 333, 747, 333, 0xB27E57, 2);
            for (int i = 0; i < 7; i++) {
                int x = 282 + i * 77;
                shade(g, x - 5, 336, 10, 5, .22);
                fill(g, x - 2, 326, 4, 15, 3, 0x876143);
                fill(g, x - 4, 325, 8, 4, 3, 0xBA8D57);
            }
        }

        private static void pickup(Graphics2D g) {
            shade(g, 821, 332, 199, 79, .21);
            grad(g, 817, 317, 203, 62, 10, 0xC99867, 0x986247);
            fill(g, 823, 346, 191, 28, 3, 0x825239);
            for (int i = 0; i < 7; i++) line(g, 832 + i * 24, 348, 832 + i * 24, 371, 0xB37D56, 1);
            border(g, 822, 323, 193, 20, 5, 0xE3BB89, 1);
            box(g, 847, 319, 44, 17, false);
            box(g, 856, 313, 44, 17, true);
            pizza(g, 930, 329, 15, false);
            fill(g, 838, 353, 102, 18, 6, 0x583C2D);
            lettering(g, "RECOGIDA", 856, 366, 11, 0xF9E1B2);
            pill(g, 956, 383, 62, 19, 0x3D5844, PARCHMENT, "SALIDA", 10);
        }

        private static void billBoard(Graphics2D g) {
            shade(g, 816, 226, 204, 89, .22);
            grad(g, 815, 220, 205, 85, 11, 0x3B4C36, 0x24362B);
            border(g, 818, 223, 199, 79, 9, 0xB69B61, 1);
            fill(g, 826, 231, 182, 20, 5, 0x475941);
            lettering(g, "PEDIDOS", 834, 245, 12, 0xF6D48A);
            line(g, 830, 275, 1004, 275, 0x667452, 1);
        }

        private void drawOrderBoard(Graphics2D g) {
            var active = live == null ? List.<Run.Client>of() : live.active();
            Run.Client next = active.isEmpty() ? null : active.get(0);
            tag(g, 832, 269, next == null ? "Cocina disponible" : "Preparando " + next.ticket(),
                    11, next == null ? 0xB3C9A3 : 0xF8D889);
            if (active.size() > 1) tag(g, 979, 269, "+" + (active.size() - 1), 10, 0xF6D48A);
            tag(g, 832, 292, lastDelivery == 0 ? "Entregas pendientes" : "Última entrega " + ticket(lastDelivery), 11, 0xD2E2B7);
        }

        private void drawStations(Graphics2D g, double phase) {
            counters.clear();
            int total = live == null ? idleStations : live.config().servers();
            int first = stationPage * 8 + 1;
            int count = Math.min(8, Math.max(1, total - first + 1));
            int width = count > 5 ? 90 : 118;
            for (int lane = 0; lane < count; lane++) {
                int id = first + lane;
                double x = stationX(lane, count), left = x - width / 2.0;
                boolean hover = hoverStation == id;
                Run.Server station = live == null ? null : live.servers().get(id - 1);
                boolean busy = station != null && station.client() > 0;
                if (hover) grad(g, left - 5, 76, width + 10, 131, 8, 0xF0CA8A, 0xCE9C61);
                else grad(g, left, 79, width, 122, 9, 0xF5E7C8, 0xBD9464);
                fill(g, left + 4, 106, width - 8, 47, 5, 0xD3C5A3);
                for (int y = 110; y <= 145; y += 11) line(g, left + 8, y, left + width - 8, y, 0xE0D5B5, 1);
                plant(g, x - width * .36, 132, .43);
                chef(g, x + width * .16, 144, busy, phase + lane);
                grad(g, left + 4, 149, width - 8, 43, 7, 0xCB9C69, 0x845840);
                border(g, left + 5, 150, width - 10, 41, 6, 0xDEC295, 1);
                fill(g, x - 28, 151, 54, 16, 5, busy ? 0x7B5B44 : 0x9D7754);
                if (busy) pizza(g, x - 5, 159, 13, station.client() % 2 == 0);
                else box(g, x - 19, 154, 35, 10, false);
                pill(g, left + 5, 82, width - 10, 20, busy ? RED : GREEN, 0xFFF6DE,
                        busy ? "E" + id + "  ·  PREPARANDO" : "E" + id + "  ·  LIBRE", count > 5 ? 8 : 10);
                int done = station == null ? 0 : station.completed();
                lettering(g, done + (done == 1 ? " entrega" : " entregas"), left + 11, 175, 10, 0x382B24);
                counters.put(id, new Rectangle2D.Double(left, 78, width, 123));
            }
        }

        private static double stationX(int lane, int total) {
            double gap = Math.min(176, 742.0 / Math.max(total, 1));
            return 625 + (lane - (total - 1) / 2.0) * gap;
        }

        private void paintVisitor(Graphics2D g, long id, Sprite s, double phase) {
            double x = s.x, y = s.y;
            double step = s.moving && !compact ? Math.sin(phase * 16 + id) * 3.5 : 0;
            shade(g, x - 13, y + 1, 28, 9, .25);
            drawCustomer(g, id, x, y, step, s.leaving);
            boolean selected = hoverVisitor == id;
            int badge = s.rejected ? RED : selected ? 0x3A5543 : 0xFFFAE9;
            int ink = s.rejected || selected ? PARCHMENT : DARK;
            String label = s.rejected ? "CUPO LLENO" : ticket(id);
            int width = s.rejected ? 88 : Math.max(53, label.length() * 7 + 10);
            pill(g, x - width / 2.0, y - 54, width, 18, badge, ink, label, 10);
            if (s.queuePosition > 0 && !s.rejected && !s.leaving) {
                pill(g, x + 10, y - 31, 21, 16, GOLD, DARK, Integer.toString(s.queuePosition), 9);
            }
            if (s.client != null && !s.leaving && !s.arriving && s.client.server() > 0 && live != null) {
                double elapsed = live.summary().time() - s.client.start();
                double service = s.client.scheduledEnd() - s.client.start();
                double share = service > 0 ? Math.max(0, Math.min(1, elapsed / service)) : 0;
                fill(g, x - 23, y + 10, 46, 5, 4, 0xE4C7A4);
                fill(g, x - 23, y + 10, 46 * share, 5, 4, RED);
            }
        }

        private static void drawCustomer(Graphics2D g, long id, double x, double y, double step, boolean leaving) {
            int cloth = CLOTHES[(int) (id % CLOTHES.length)];
            int skin = SKIN[(int) (id % SKIN.length)];
            int hair = HAIR[(int) (id % HAIR.length)];
            fill(g, x - 8, y - 12, 6, 14 + step, 4, 0x4D4140);
            fill(g, x + 2, y - 12, 6, 14 - step, 4, 0x4D4140);
            fill(g, x - 9, y + step - 1, 8, 4, 3, 0x43352F);
            fill(g, x + 1, y - step - 1, 8, 4, 3, 0x43352F);
            grad(g, x - 11, y - 32, 22, 23, 12, cloth, shadeOf(cloth));
            fill(g, x - 13, y - 26, 6, 14, 3, cloth);
            fill(g, x + 7, y - 26, 6, 14, 3, cloth);
            oval(g, x - 13, y - 16, 5, 5, skin);
            oval(g, x + 8, y - 16, 5, 5, skin);
            oval(g, x - 8, y - 46, 16, 19, skin);
            fill(g, x - 8, y - 45, 16, 7, 6, hair);
            if (id % 4 == 0) {
                fill(g, x - 7, y - 38, 14, 3, 3, 0x545354);
                line(g, x - 2, y - 35, x + 2, y - 35, 0xDCC6A5, 1);
            } else {
                oval(g, x - 4, y - 37, 2, 2, hair);
                oval(g, x + 2, y - 37, 2, 2, hair);
            }
            if (id % 3 == 0) line(g, x - 5, y - 27, x + 8, y - 11, 0xEBD7A4, 1.5f);
            if (id % 3 == 1) fill(g, x - 9, y - 31, 18, 3, 2, 0xD9AE70);
            if (leaving) box(g, x - 12, y - 19, 24, 11, true);
        }

        private static void chef(Graphics2D g, double x, double y, boolean busy, double phase) {
            shade(g, x - 14, y - 1, 28, 8, .22);
            grad(g, x - 12, y - 24, 24, 25, 9, 0xF7E7C5, 0xC8AC82);
            fill(g, x - 8, y - 19, 16, 20, 5, 0x596F4B);
            fill(g, x - 6, y - 18, 12, 5, 2, 0x819571);
            oval(g, x - 7, y - 37, 14, 16, 0xD8A474);
            oval(g, x - 6, y - 46, 12, 11, 0xFFF4D8);
            oval(g, x - 10, y - 43, 11, 9, 0xFFF4D8);
            oval(g, x, y - 43, 11, 9, 0xFFF4D8);
            fill(g, x - 8, y - 36, 16, 5, 3, 0xECE0BF);
            oval(g, x - 4, y - 29, 2, 2, 0x49332A);
            oval(g, x + 2, y - 29, 2, 2, 0x49332A);
            double shift = busy ? Math.sin(phase * 8) * 6 : 0;
            line(g, x - 11, y - 15, x - 19 + shift, y - 3, 0xF0E2C4, 5);
            line(g, x + 11, y - 15, x + 18 - shift, y - 4, 0xF0E2C4, 5);
            oval(g, x - 21 + shift, y - 5, 5, 5, 0xD8A474);
            oval(g, x + 16 - shift, y - 6, 5, 5, 0xD8A474);
        }

        private static void pizza(Graphics2D g, double x, double y, double radius, boolean basil) {
            shade(g, x - radius - 1, y - 2, 2 * radius + 3, radius + 3, .32);
            oval(g, x - radius, y - .55 * radius, 2 * radius, 1.2 * radius, 0x9C582D);
            oval(g, x - radius, y - .62 * radius, 2 * radius, 1.12 * radius, 0xE8A759);
            oval(g, x - .83 * radius, y - .52 * radius, 1.66 * radius, .93 * radius, 0xB35132);
            oval(g, x - .71 * radius, y - .46 * radius, 1.42 * radius, .82 * radius, 0xF4C676);
            for (int i = 0; i < 7; i++) {
                double angle = i * Math.PI * 2 / 7 + .18;
                double rx = x + Math.cos(angle) * radius * .49;
                double ry = y + Math.sin(angle) * radius * .29 - radius * .07;
                oval(g, rx - radius * .11, ry - radius * .07, radius * .21, radius * .15, basil && i % 2 == 0 ? 0x5A804F : 0xAD4534);
            }
            line(g, x - radius * .5, y - radius * .34, x + radius * .47, y + radius * .21, 0xFFDA8F, .8f);
        }

        private static void box(Graphics2D g, double x, double y, double w, double h, boolean marked) {
            fill(g, x + 1, y + 4, w, h, 3, 0x8D5F42);
            grad(g, x, y, w, h, 3, 0xF3D5A4, 0xC99E6C);
            border(g, x + 1, y + 1, w - 2, h - 2, 3, 0xA87952, .8f);
            if (marked) oval(g, x + w * .40, y + h * .22, w * .20, h * .55, RED);
        }

        private static void plant(Graphics2D g, double x, double y, double factor) {
            var p = (Graphics2D) g.create();
            p.translate(x, y);
            p.scale(factor, factor);
            shade(p, -16, 8, 32, 12, .23);
            grad(p, -12, 0, 24, 17, 6, 0xC38156, 0x895640);
            oval(p, -13, -4, 26, 8, 0x6E4D38);
            for (int i = 0; i < 7; i++) {
                double angle = Math.PI / 6 + i * Math.PI / 9;
                double xx = Math.cos(angle) * 20, yy = -Math.sin(angle) * 24;
                line(p, 0, 1, xx, yy, 0x748354, 1);
                var leaf = (Graphics2D) p.create();
                leaf.translate(xx, yy);
                leaf.rotate(-angle);
                oval(leaf, -2, -4, 13, 8, i % 2 == 0 ? 0x7D9B62 : 0x577B52);
                line(leaf, 0, 0, 8, 0, 0x92AD76, 1);
                leaf.dispose();
            }
            p.dispose();
        }

        private static String ticket(long id) { return "C-%03d".formatted(id); }
        private static Color color(int rgb) { return new Color(rgb); }
        private static int shadeOf(int rgb) { return color(rgb).darker().getRGB() & 0xFFFFFF; }
        private static void smooth(Graphics2D g) {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        }

        private static void fill(Graphics2D g, double x, double y, double w, double h, double radius, int rgb) {
            g.setColor(color(rgb));
            g.fill(new RoundRectangle2D.Double(x, y, w, h, radius, radius));
        }

        private static void grad(Graphics2D g, double x, double y, double w, double h, double radius, int upper, int lower) {
            g.setPaint(new GradientPaint((float) x, (float) y, color(upper), (float) x, (float) (y + h), color(lower)));
            g.fill(new RoundRectangle2D.Double(x, y, w, h, radius, radius));
        }

        private static void border(Graphics2D g, double x, double y, double w, double h, double radius, int rgb, float weight) {
            g.setColor(color(rgb));
            g.setStroke(new BasicStroke(weight));
            g.draw(new RoundRectangle2D.Double(x, y, w, h, radius, radius));
        }

        private static void oval(Graphics2D g, double x, double y, double w, double h, int rgb) {
            g.setColor(color(rgb));
            g.fill(new Ellipse2D.Double(x, y, w, h));
        }

        private static void shade(Graphics2D g, double x, double y, double w, double h, double opacity) {
            g.setColor(new Color(59, 38, 27, (int) (255 * opacity)));
            g.fill(new Ellipse2D.Double(x, y, w, h));
        }

        private static void line(Graphics2D g, double x, double y, double a, double b, int rgb, float weight) {
            g.setColor(color(rgb));
            g.setStroke(new BasicStroke(weight, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(new Line2D.Double(x, y, a, b));
        }

        private static void tag(Graphics2D g, double x, double y, String s, int size, int rgb) {
            View.font(g, size, false, color(rgb));
            g.drawString(s, (float) x, (float) y);
        }

        private static void lettering(Graphics2D g, String s, double x, double y, int size, int rgb) {
            View.font(g, size, true, color(rgb));
            g.drawString(s, (float) x, (float) y);
        }

        private static void serif(Graphics2D g, String s, double x, double y, int size, int rgb) {
            g.setFont(new Font(Font.SERIF, Font.BOLD, size));
            g.setColor(color(rgb));
            g.drawString(s, (float) (x - g.getFontMetrics().stringWidth(s) / 2.0), (float) y);
        }

        private static void pill(Graphics2D g, double x, double y, double w, double h, int background, int ink, String s, int size) {
            fill(g, x, y, w, h, 8, background);
            View.font(g, size, true, color(ink));
            g.drawString(s, (float) (x + (w - g.getFontMetrics().stringWidth(s)) / 2),
                    (float) (y + (h + g.getFontMetrics().getAscent() - g.getFontMetrics().getDescent()) / 2));
        }
    }

    private static final class ReportPanel extends JPanel {
        private final Window window;
        private final JTextArea preview = new JTextArea();
        private final JLabel caption = View.muted("Inicia una corrida para generar su informe.");

        ReportPanel(Window window) {
            super(new BorderLayout());
            this.window = window;
            setOpaque(false);
            var controls = View.column();
            View.add(controls, View.section("Exportación de resultados"), 5);
            View.add(controls, caption, 10);
            View.add(controls, View.row(View.button("Reporte general TXT", true, this::report),
                    View.button("Clientes CSV", false, this::clients),
                    View.button("Indicadores CSV", false, this::statistics),
                    View.button("Comparación CSV", false, this::compare),
                    View.button("Actualizar vista", false, window::refreshReport)), 0);
            var area = View.panel();
            area.add(View.card(controls), BorderLayout.NORTH);
            preview.setEditable(false);
            preview.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
            preview.setForeground(View.ink());
            preview.setBackground(View.surface());
            preview.setBorder(new EmptyBorder(8, 10, 8, 10));
            preview.getAccessibleContext().setAccessibleName("Vista previa del informe general");
            var reader = View.panel();
            reader.add(View.section("Vista previa del reporte"), BorderLayout.NORTH);
            reader.add(View.scroll(preview));
            area.add(View.card(reader));
            add(area);
        }

        void refresh(Run run) {
            if (run == null) {
                caption.setText("Inicia una corrida para generar su informe.");
                preview.setText("La vista previa se llenará con los resultados de la corrida.");
            } else {
                caption.setText(run.config().name() + " · " + run.config().model() + " · " + Tables.clock(run.summary().time()));
                preview.setText(Exports.document(run));
            }
            preview.setCaretPosition(0);
        }

        private Run observed() {
            Run run = window.fullRun();
            if (run == null) window.notice("Inicia una corrida y espera a que termine el avance rápido, si está activo.");
            return run;
        }
        private void report() {
            Run run = observed();
            if (run != null) window.export("txt", "QueueLab-reporte", file -> Exports.report(file, run));
        }
        private void clients() {
            Run run = observed();
            if (run != null) window.export("csv", "QueueLab-clientes", file -> Exports.csv(file, Tables.clients(run)));
        }
        private void statistics() {
            Run run = observed();
            if (run != null) window.export("csv", "QueueLab-indicadores", file -> Exports.csv(file, Tables.summary(run)));
        }
        private void compare() {
            List<Comparison.Row> rows = window.compared();
            if (rows.isEmpty()) window.notice("Ejecuta primero el experimento del comparador de modelos.");
            else window.export("csv", "QueueLab-comparacion", file -> Exports.csv(file, ComparePanel.fullTable(rows)));
        }
    }

    private static final class StatisticsPanel extends JPanel {
        private final Window window;
        private final JTabbedPane tabs = new JTabbedPane();
        private final JTable metrics = View.table(), differences = View.table(), clients = View.table(),
                events = View.table(), servers = View.table(), priorities = View.table();
        private final JPanel chartHolder = View.panel();
        private final JPanel mainSummary = View.column();
        private final JComboBox<Charts.Type> chartType = View.combo(Charts.Type.values());
        private final JTextField idFilter = new JTextField(9);
        private final JComboBox<Object> stateFilter = withAll(Run.Status.values());
        private final JComboBox<Object> priorityFilter = withAll(Run.Priority.values());
        private final JComboBox<Object> serverFilter = new JComboBox<>(new Object[]{"Todos"});
        private final JComboBox<Object> eventFilter = withAll(Run.Kind.values());
        private final JLabel banner = View.muted("Inicia o abre una corrida para consultar sus observaciones.");
        private Run run;
        private int serverCount;
        private PlotPanel chartPanel;

        StatisticsPanel(Window window) {
            super(new BorderLayout(0, 10));
            this.window = window;
            setOpaque(false);
            add(banner, BorderLayout.NORTH);
            tabs.addTab("Indicadores", indicators());
            tabs.addTab("Gráficas", charts());
            tabs.addTab("Clientes", clients());
            tabs.addTab("Bitácora", events());
            tabs.addTab("Estaciones", View.card(View.tableScroll(servers, 450)));
            tabs.addTab("Teoría y simulación", comparison());
            tabs.addChangeListener(e -> render());
            add(tabs);
            idFilter.setToolTipText("Buscar ID o turno, por ejemplo C-004.");
            idFilter.getDocument().addDocumentListener(new DocumentListener() {
                public void insertUpdate(DocumentEvent e) { filterClients(); }
                public void removeUpdate(DocumentEvent e) { filterClients(); }
                public void changedUpdate(DocumentEvent e) { filterClients(); }
            });
            stateFilter.addActionListener(e -> filterClients());
            serverFilter.addActionListener(e -> filterClients());
            priorityFilter.addActionListener(e -> filterClients());
            eventFilter.addActionListener(e -> filterEvents());
            render();
        }

        private static JComboBox<Object> withAll(Object[] objects) {
            var all = new JComboBox<Object>();
            all.addItem("Todos");
            for (Object object : objects) all.addItem(object);
            return all;
        }

        private JPanel indicators() {
            var section = View.column();
            View.add(section, View.card(mainSummary), 10);
            View.add(section, View.card(View.tableScroll(metrics, 440), 12), 10);
            var details = View.panel();
            details.add(View.section("Cohortes por prioridad"), BorderLayout.NORTH);
            details.add(View.tableScroll(priorities, 130));
            View.add(section, View.card(details), 0);
            var panel = View.panel();
            panel.add(View.scroll(section));
            return panel;
        }

        private JPanel charts() {
            var controls = View.row(View.muted("Gráfica"), chartType,
                    View.button("Exportar PNG", false, () -> {
                        if (run == null) window.notice("Abre o inicia una corrida antes de exportar.");
                        else {
                            var selected = (Charts.Type) chartType.getSelectedItem();
                            Run snapshot = window.fullRun();
                            if (snapshot == null) return;
                            window.export("png", "queuelab-" + selected.name().toLowerCase(java.util.Locale.ROOT),
                                    file -> Exports.png(file, Charts.create(selected, snapshot)));
                        }
                    }));
            chartType.addActionListener(e -> drawChart());
            var p = View.panel();
            p.add(controls, BorderLayout.NORTH);
            p.add(chartHolder);
            return View.card(p);
        }

        private JPanel clients() {
            var layout = View.panel();
            layout.add(View.row(View.muted("Turno"), idFilter, View.muted("Estado"), stateFilter,
                    View.muted("Estación"), serverFilter, View.muted("Prioridad"), priorityFilter), BorderLayout.NORTH);
            layout.add(View.tableScroll(clients, 370));
            layout.add(View.row(View.button("Exportar CSV", false, () -> exportRows(false))), BorderLayout.SOUTH);
            return View.card(layout);
        }

        private JPanel events() {
            var layout = View.panel();
            layout.add(View.row(View.muted("Tipo de evento"), eventFilter), BorderLayout.NORTH);
            layout.add(View.tableScroll(events, 370));
            layout.add(View.row(View.button("Exportar bitácora CSV", false, () -> exportRows(true))), BorderLayout.SOUTH);
            return View.card(layout);
        }

        private JPanel comparison() {
            var panel = View.panel();
            panel.add(View.paragraph("Los valores estacionarios sirven como referencia. La duración, el estado inicial y los clientes pendientes pueden producir diferencias. Los tiempos por clase de prioridad son experimentales."), BorderLayout.NORTH);
            panel.add(View.tableScroll(differences, 420));
            return View.card(panel);
        }

        void showEvents() { tabs.setSelectedIndex(3); }
        void refresh(Run value, boolean partial) {
            run = value;
            if (run == null) {
                banner.setText("Inicia o abre una corrida para consultar sus observaciones.");
            } else {
                banner.setText(run.config().name() + "  ·  " + run.config().model() + "  ·  " + Tables.clock(run.summary().time())
                        + (partial ? "  ·  Registros recientes en vivo. Los recuentos y promedios temporales cubren la ventana completa." : ""));
            }
            render();
        }

        private void render() {
            if (run == null) {
                if (tabs.getSelectedIndex() == 1) drawChart();
                for (var table : List.of(metrics, differences, clients, events, servers, priorities)) {
                    if (table.getModel() instanceof View.Rows) View.fillTable(table, Tables.list(new String[0], List.of()));
                }
                mainSummary.removeAll();
                mainSummary.revalidate();
                mainSummary.repaint();
                return;
            }
            switch (tabs.getSelectedIndex()) {
                case 0 -> {
                    var s = run.summary();
                    mainSummary.removeAll();
                    JPanel grid = new JPanel(new GridLayout(0, 4, 9, 9));
                    grid.setOpaque(false);
                    addIndicators(grid, s);
                    View.add(mainSummary, grid, 0);
                    mainSummary.revalidate();
                    mainSummary.repaint();
                    View.fillTable(metrics, Tables.summary(run));
                    View.fillTable(priorities, Tables.priorities(run));
                }
                case 1 -> drawChart();
                case 2 -> {
                    if (serverCount != run.config().servers()) {
                        serverCount = run.config().servers();
                        serverFilter.removeAllItems();
                        serverFilter.addItem("Todos");
                        for (int i = 1; i <= serverCount; i++) serverFilter.addItem(i);
                    }
                    List<? extends RowSorter.SortKey> keys = clients.getRowSorter() == null ? List.of() : clients.getRowSorter().getSortKeys();
                    View.fillTable(clients, Tables.clients(run));
                    clients.getRowSorter().setSortKeys(keys);
                    filterClients();
                }
                case 3 -> {
                    List<? extends RowSorter.SortKey> keys = events.getRowSorter() == null ? List.of() : events.getRowSorter().getSortKeys();
                    View.fillTable(events, Tables.events(run));
                    events.getRowSorter().setSortKeys(keys);
                    filterEvents();
                }
                case 4 -> View.fillTable(servers, Tables.servers(run));
                case 5 -> View.fillTable(differences, Tables.comparison(run));
                default -> { }
            }
        }

        private void addIndicators(JPanel grid, Run.Summary s) {
            String[] labels = {"Intentos de llegada", "Admisiones", "Atenciones completas", "Rechazos",
                    "Esperando", "En atención", "Presentes", "Fila máxima",
                    "Espera media · Wq", "Servicio medio", "Permanencia media · W", "Utilización",
                    "Sistema vacío · P₀", "Admisiones efectivas", "Salidas efectivas", "Porcentaje de rechazo",
                    "Población media · L", "Fila media · Lq"};
            String[] values = {"" + s.attempts(), "" + s.admitted(), "" + s.completed(), "" + s.rejected(),
                    "" + s.waiting(), "" + s.busy(), "" + s.present(), "" + s.maxQueue(),
                    Tables.shortNumber(s.waitTimes().mean()), Tables.shortNumber(s.serviceTimes().mean()),
                    Tables.shortNumber(s.totalTimes().mean()), Tables.percent(s.utilization()),
                    Tables.percent(s.empty()), Tables.shortNumber(s.effectiveArrival()),
                    Tables.shortNumber(s.effectiveDeparture()), Tables.percent(s.blocking()),
                    Tables.shortNumber(s.l()), Tables.shortNumber(s.lq())};
            String[] suffixes = {"acumulado", "acumulado", "acumulado", "acumulado",
                    "instantáneo", "instantáneo", "instantáneo", "máximo observado",
                    "min · atención completa", "min · atención completa", "min · atención completa", "tiempo ocupado",
                    "tiempo observado", "clientes/h", "clientes/h", "rechazos / intentos",
                    "media temporal", "media temporal"};
            for (int i = 0; i < labels.length; i++)
                grid.add(View.kpi(labels[i], View.value(values[i]), suffixes[i]));
        }

        private void drawChart() {
            var chart = Charts.create((Charts.Type) chartType.getSelectedItem(), run);
            if (chartPanel == null) {
                chartPanel = Charts.panel(chart);
                chartPanel.setPreferredSize(new Dimension(730, 470));
                chartHolder.add(chartPanel);
                chartHolder.revalidate();
            } else chartPanel.setChart(chart);
        }

        private record ClientFilter(String id, Object status, Object server, Object priority) {
            boolean accept(Object[] data) {
                return (id.isEmpty() || data[0].toString().contains(id) || data[1].toString().contains(id))
                        && (!(status instanceof Run.Status) || status == data[11])
                        && (!(server instanceof Integer) || server.equals(data[10]))
                        && (!(priority instanceof Run.Priority) || priority == data[2]);
            }
        }

        private ClientFilter clientFilter() {
            return new ClientFilter(idFilter.getText().strip().toUpperCase(java.util.Locale.ROOT), stateFilter.getSelectedItem(),
                    serverFilter.getSelectedItem(), priorityFilter.getSelectedItem());
        }

        private void filterClients() {
            if (!(clients.getModel() instanceof View.Rows rows)) return;
            var filter = clientFilter();
            setFilter(clients, i -> filter.accept(rows.data.row().apply(i)));
        }

        private void filterEvents() {
            if (!(events.getModel() instanceof View.Rows rows)) return;
            Object kind = eventFilter.getSelectedItem();
            setFilter(events, i -> !(kind instanceof Run.Kind) || kind == rows.data.row().apply(i)[2]);
        }

        @SuppressWarnings("unchecked")
        private void setFilter(JTable table, java.util.function.IntPredicate filter) {
            var sorter = (TableRowSorter<View.Rows>) table.getRowSorter();
            sorter.setRowFilter(new RowFilter<>() {
                public boolean include(Entry<? extends View.Rows, ? extends Integer> entry) {
                    return filter.test(entry.getIdentifier());
                }
            });
        }

        private void exportRows(boolean event) {
            Run snapshot = window.fullRun();
            if (snapshot == null) {
                window.notice("Abre o inicia una corrida antes de exportar.");
                return;
            }
            var filter = clientFilter();
            Object kind = eventFilter.getSelectedItem();
            window.export("csv", event ? "bitacora" : "clientes", file -> {
                Tables.Data all = event ? Tables.events(snapshot) : Tables.clients(snapshot);
                List<Object[]> selected = new ArrayList<>();
                for (int i = 0; i < all.size(); i++) {
                    var row = all.row().apply(i);
                    if (event ? !(kind instanceof Run.Kind) || kind == row[2] : filter.accept(row)) selected.add(row);
                }
                var filtered = Tables.list(all.columns(), selected);
                Exports.csv(file, filtered);
            });
        }
    }

    private static final class View {
        static final Color NAV = new Color(0x263B2E);
        static final Color WHITE = Color.WHITE;
        static final Color PRIMARY = new Color(0xA53E2E);
        static final Color SAGE = new Color(0xE7AD64);
        static final Color MINT = new Color(0x41684C);
        static final Color ORANGE = new Color(0x8D5821);
        static final Color RED = new Color(0xA53E2E);

        private View() {}
        static Color bg() { return new Color(0xF4EDE1); }
        static Color surface() { return new Color(0xFFFBF4); }
        static Color line() { return new Color(0xE6D9C5); }
        static Color ink() { return new Color(0x392922); }
        static Color muted() { return new Color(0x6B594C); }
        static Color accent() { return new Color(0x82442B); }
        static Color softAccent() { return new Color(0xF2E2CA); }

        static void theme() {
            Locale spanish = Locale.forLanguageTag("es-MX");
            Locale.setDefault(spanish);
            JComponent.setDefaultLocale(spanish);
            var font = new javax.swing.plaf.FontUIResource("SansSerif", Font.PLAIN, 14);
            for (var key : UIManager.getDefaults().keySet().toArray())
                if (UIManager.get(key) instanceof javax.swing.plaf.FontUIResource) UIManager.put(key, font);
            UIManager.put("OptionPane.yesButtonText", "Sí");
            UIManager.put("OptionPane.noButtonText", "No");
            UIManager.put("OptionPane.okButtonText", "Aceptar");
            UIManager.put("OptionPane.cancelButtonText", "Cancelar");
            UIManager.put("FileChooser.saveButtonText", "Guardar");
            UIManager.put("FileChooser.cancelButtonText", "Cancelar");
            UIManager.put("Panel.background", bg());
            UIManager.put("TabbedPane.background", surface());
            UIManager.put("TabbedPane.selected", softAccent());
            UIManager.put("TabbedPane.contentAreaColor", line());
            UIManager.put("TabbedPane.light", line());
            UIManager.put("TabbedPane.highlight", line());
            UIManager.put("TabbedPane.darkShadow", line());
            UIManager.put("TabbedPane.shadow", line());
            UIManager.put("TextField.background", surface());
            UIManager.put("TextField.foreground", ink());
            UIManager.put("TextField.inactiveBackground", bg());
            UIManager.put("ComboBox.background", surface());
            UIManager.put("ComboBox.foreground", ink());
            UIManager.put("TextArea.background", surface());
            UIManager.put("Label.foreground", ink());
            UIManager.put("TableHeader.background", new Color(0xF2E7D5));
            UIManager.put("TableHeader.foreground", ink());
            UIManager.put("Table.selectionBackground", softAccent());
            UIManager.put("Table.selectionForeground", ink());
            UIManager.put("ScrollBar.width", 13);
            UIManager.put("ProgressBar.background", new Color(0xEDDFC9));
            UIManager.put("ProgressBar.foreground", PRIMARY);
            UIManager.put("ProgressBar.selectionForeground", WHITE);
            UIManager.put("ProgressBar.selectionBackground", ink());
        }

        static JLabel label(String value, int size, int weight, Color color) {
            JLabel label = new JLabel(value);
            label.setFont(new Font("SansSerif", weight, size));
            label.setForeground(color);
            return label;
        }

        static JLabel text(String text) { return label(text, 14, Font.PLAIN, ink()); }
        static JLabel muted(String text) { return label(text, 13, Font.PLAIN, muted()); }
        static JLabel title(String text) {
            JLabel label = label(text, 29, Font.BOLD, ink());
            label.setFont(new Font(Font.SERIF, Font.BOLD, 29));
            return label;
        }
        static JLabel section(String text) { return label(text, 17, Font.BOLD, ink()); }

        static JTextArea paragraph(String value) {
            var area = new JTextArea(value);
            area.setFont(new Font("SansSerif", Font.PLAIN, 14));
            area.setForeground(muted());
            area.setBackground(surface());
            area.setBorder(null);
            area.setEditable(false);
            area.setFocusable(false);
            area.setOpaque(false);
            area.setLineWrap(true);
            area.setWrapStyleWord(true);
            return area;
        }

        static JPanel column() {
            JPanel p = new JPanel();
            p.setOpaque(false);
            p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
            return p;
        }

        static void add(JPanel stack, Component item, int gap) {
            if (item instanceof JComponent c) c.setAlignmentX(Component.LEFT_ALIGNMENT);
            stack.add(item);
            if (gap > 0) stack.add(Box.createVerticalStrut(gap));
        }

        static JPanel row(Component... items) {
            JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            p.setOpaque(false);
            for (Component item : items) p.add(item);
            return p;
        }

        static JPanel panel() {
            JPanel p = new JPanel(new BorderLayout(10, 10));
            p.setOpaque(false);
            return p;
        }

        static JPanel card(Component contents) { return card(contents, 16); }
        static JPanel card(Component contents, int pad) {
            JPanel p = new JPanel(new BorderLayout()) {
                @Override protected void paintComponent(Graphics graphics) {
                    super.paintComponent(graphics);
                    Graphics2D g = (Graphics2D) graphics.create();
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g.setColor(surface());
                    g.fillRoundRect(1, 1, getWidth() - 2, getHeight() - 3, 19, 19);
                    g.setColor(line());
                    g.drawRoundRect(1, 1, getWidth() - 3, getHeight() - 3, 19, 19);
                    g.dispose();
                }
            };
            p.setOpaque(false);
            p.setBorder(new EmptyBorder(pad, pad, pad, pad));
            p.add(contents);
            return p;
        }

        static JButton button(String title, boolean primary, Runnable action) {
            return styledButton(title, primary, false, action);
        }

        static JButton styledButton(String title, boolean primary, boolean navigation, Runnable action) {
            var b = new JButton(title) {
                @Override protected void paintComponent(Graphics graphics) {
                    var g = (Graphics2D) graphics.create();
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    var model = getModel();
                    Color background;
                    if (navigation) {
                        background = model.isSelected() ? new Color(0x3A5240)
                                : model.isRollover() ? new Color(0x304735) : NAV;
                    } else if (!isEnabled()) {
                        background = new Color(0xEEE8DF);
                    } else if (primary) {
                        background = model.isPressed() ? new Color(0x7C3024)
                                : model.isRollover() ? new Color(0x8E3427) : PRIMARY;
                    } else {
                        background = model.isRollover() ? new Color(0xF6EBDD) : surface();
                    }
                    g.setColor(background);
                    g.fillRoundRect(1, 1, getWidth() - 3, getHeight() - 3, 12, 12);
                    if (!navigation || isFocusOwner()) {
                        g.setColor(isFocusOwner() ? new Color(0xB67647) : primary ? background : line());
                        g.drawRoundRect(1, 1, getWidth() - 3, getHeight() - 3, 12, 12);
                    }
                    if (navigation && model.isSelected()) {
                        g.setColor(SAGE);
                        g.fillRoundRect(1, 8, 4, getHeight() - 16, 3, 3);
                    }
                    g.dispose();
                    super.paintComponent(graphics);
                }
            };
            b.setBorder(new EmptyBorder(8, 12, 8, 12));
            b.setContentAreaFilled(false);
            b.setBorderPainted(false);
            b.setFocusPainted(false);
            b.setRolloverEnabled(true);
            b.setFont(new Font("SansSerif", Font.BOLD, 13));
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            b.setForeground(navigation || primary ? WHITE : ink());
            b.addActionListener(e -> action.run());
            return b;
        }

        static JScrollPane scroll(Component content) {
            JScrollPane sc = new JScrollPane(content);
            sc.setBorder(null);
            sc.setOpaque(false);
            sc.getViewport().setOpaque(false);
            sc.getVerticalScrollBar().setUnitIncrement(19);
            sc.getVerticalScrollBar().setUI(new SmoothScrollbar());
            sc.getHorizontalScrollBar().setUI(new SmoothScrollbar());
            return sc;
        }

        private static final class SmoothScrollbar extends javax.swing.plaf.basic.BasicScrollBarUI {
            @Override protected JButton createDecreaseButton(int direction) { return invisibleButton(); }
            @Override protected JButton createIncreaseButton(int direction) { return invisibleButton(); }
            private JButton invisibleButton() {
                var button = new JButton();
                button.setPreferredSize(new Dimension(0, 0));
                button.setFocusable(false);
                return button;
            }
            @Override protected void paintTrack(Graphics g, JComponent component, Rectangle area) {
                g.setColor(new Color(0xF0E6D6));
                g.fillRect(area.x, area.y, area.width, area.height);
            }
            @Override protected void paintThumb(Graphics g, JComponent component, Rectangle area) {
                if (area.width <= 0 || area.height <= 0) return;
                var copy = (Graphics2D) g.create();
                copy.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                copy.setColor(isDragging || isThumbRollover() ? new Color(0x9D7756) : new Color(0xC5AE91));
                copy.fillRoundRect(area.x + 2, area.y + 2, area.width - 4, area.height - 4, 8, 8);
                copy.dispose();
            }
        }

        static JPanel screen(Component content) {
            JPanel p = panel();
            p.setBorder(new EmptyBorder(0, 23, 18, 23));
            p.add(content);
            return p;
        }

        static JLabel heading(String text) {
            JLabel label = section(text);
            label.setFont(new Font(Font.SERIF, Font.BOLD, 20));
            return label;
        }

        static JLabel hint(String text) { return label(text, 12, Font.PLAIN, muted()); }

        static JComponent chip(String title, Color mark) {
            var label = hint(title);
            label.setIcon(Brand.dot(mark));
            label.setIconTextGap(6);
            return label;
        }

        static Color eventColor(Run.Kind kind) {
            return switch (kind) {
                case BIRTH -> MINT;
                case DEATH -> RED;
                case FINISH -> accent();
                case REJECTION -> RED;
                case START -> ORANGE;
                default -> muted();
            };
        }

        static JTable table() {
            JTable t = new JTable();
            t.setBackground(surface());
            t.setForeground(ink());
            t.setGridColor(line());
            t.setShowVerticalLines(false);
            t.setFillsViewportHeight(true);
            t.setRowHeight(30);
            t.getTableHeader().setReorderingAllowed(false);
            t.getTableHeader().setPreferredSize(new Dimension(0, 32));
            t.setAutoCreateRowSorter(true);
            return t;
        }

        static final class Rows extends AbstractTableModel {
            final Tables.Data data;
            Rows(Tables.Data data) { this.data = data; }
            public int getRowCount() { return data.size(); }
            public int getColumnCount() { return data.columns().length; }
            public String getColumnName(int i) { return data.columns()[i]; }
            public Object getValueAt(int row, int column) { return data.row().apply(row)[column]; }
        }

        static void fillTable(JTable table, Tables.Data data) {
            table.setModel(new Rows(data));
            table.setAutoResizeMode(data.columns().length >= 10 ? JTable.AUTO_RESIZE_OFF : JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
            var headerFont = table.getTableHeader().getFont();
            var headerMetrics = table.getFontMetrics(headerFont);
            for (int i = 0; i < data.columns().length; i++) {
                var col = table.getColumnModel().getColumn(i);
                col.setPreferredWidth(Math.max(i == 0 ? 47 : 83, headerMetrics.stringWidth(data.columns()[i]) + 21));
            }
            table.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
                @Override public Component getTableCellRendererComponent(JTable t, Object value, boolean selected,
                        boolean focused, int row, int col) {
                    Object formatted = value instanceof Double d ? Tables.shortNumber(d) : Tables.cell(value);
                    var label = (JLabel) super.getTableCellRendererComponent(t, formatted, selected, focused, row, col);
                    label.setBorder(new EmptyBorder(0, 7, 0, 7));
                    label.setHorizontalAlignment(value instanceof Number ? RIGHT : LEFT);
                    if (!selected) label.setBackground(row % 2 == 0 ? surface() : bg());
                    if (value instanceof Run.Kind k) label.setForeground(eventColor(k));
                    else if (!selected) label.setForeground(ink());
                    label.setToolTipText(formatted.toString());
                    return label;
                }
            });
            if (table.getRowSorter() instanceof javax.swing.table.TableRowSorter<?> sorter) {
                for (int i = 0; i < table.getColumnCount(); i++) sorter.setComparator(i, (a, b) -> {
                    if (a instanceof Number x && b instanceof Number y) return Double.compare(x.doubleValue(), y.doubleValue());
                    return a.toString().compareToIgnoreCase(b.toString());
                });
            }
        }

        static JScrollPane tableScroll(JTable table, int height) {
            var pane = scroll(table);
            pane.setPreferredSize(new Dimension(500, height));
            pane.getViewport().setBackground(surface());
            pane.getViewport().setOpaque(true);
            return pane;
        }

        static <T> JComboBox<T> combo(T[] items) {
            return new JComboBox<>(items);
        }

        static JPanel kpi(String label, JLabel value, String unit) {
            JPanel contents = column();
            add(contents, muted(label), 6);
            add(contents, value, 4);
            add(contents, muted(unit), 0);
            return card(contents, 9);
        }

        static JLabel value(String text) {
            JLabel label = label(text, 26, Font.BOLD, ink());
            label.setFont(new Font(Font.SERIF, Font.BOLD, 26));
            return label;
        }

        static void font(Graphics2D g, int size, boolean bold, Color color) {
            g.setFont(new Font("SansSerif", bold ? Font.BOLD : Font.PLAIN, size));
            g.setColor(color);
        }
    }

    private static final class Window extends JFrame {
        enum Mode { READY, RUNNING, PAUSED, FAST, DONE }
        @FunctionalInterface interface Write { void run(Path file) throws IOException; }
        private record Section(String key, String title) {}
        private static final Section[] SECTIONS = {
                new Section("live", "Simulación"), new Section("stats", "Estadísticas"),
                new Section("birth", "Nacimiento y muerte"), new Section("compare", "Comparador de modelos"),
                new Section("reports", "Reportes"), new Section("theory", "Fundamentos teóricos")
        };
        private final Map<String, JButton> navigation = new LinkedHashMap<>();
        private final JPanel pages = new JPanel(new CardLayout());
        private final JLabel current = View.title("Pizzería Forno");
        private final JLabel context = View.hint("Servicio de pedidos para llevar");
        private final JLabel headerModel = View.section("M/M/1");
        private final JLabel headerState = View.muted("Listo");
        private final JLabel headerClock = View.label("00:00:00", 18, Font.BOLD, View.ink());
        private final JButton settings = View.button("Configurar corrida", true, this::configure);
        private final JLabel footer = View.muted(" ");
        private final Timer timer;
        private final LivePanel live;
        private final StatisticsPanel stats;
        private final BirthPanel births;
        private final ComparePanel compare;
        private final ReportPanel reports;
        private final AtomicBoolean fastCancel = new AtomicBoolean();
        private String selected = "live";
        private Mode mode = Mode.READY;
        private Config configuration = Config.defaults();
        private Engine engine;
        private Engine.Live frozen;
        private Run frozenReport;
        private Run result;
        private double playback = 0.5;
        private int visualEventCursor;
        private int fastProgress;
        private long previousTick, previousStatistics;

        Window() {
            super("QueueLab — Pizzería Forno");
            setIconImage(Brand.image(96));
            setDefaultCloseOperation(DISPOSE_ON_CLOSE);
            setMinimumSize(new Dimension(1100, 630));
            Rectangle bounds = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            setSize(Math.min(1354, bounds.width), Math.min(724, bounds.height - 20));
            setLocationRelativeTo(null);
            live = new LivePanel(this);
            stats = new StatisticsPanel(this);
            births = new BirthPanel();
            compare = new ComparePanel(this, configuration);
            reports = new ReportPanel(this);
            pages.setOpaque(false);
            pages.add(View.screen(live), "live");
            pages.add(View.screen(stats), "stats");
            pages.add(View.screen(births), "birth");
            pages.add(View.screen(compare), "compare");
            pages.add(View.screen(reports), "reports");
            pages.add(View.screen(Education.create()), "theory");
            var root = new JPanel(new BorderLayout());
            root.add(sidebar(), BorderLayout.WEST);
            var content = View.panel();
            content.add(header(), BorderLayout.NORTH);
            content.add(pages);
            root.add(content);
            setContentPane(root);
            bindKeys(root);
            timer = new Timer(40, e -> tick());
            addWindowListener(new WindowAdapter() {
                @Override public void windowClosed(WindowEvent e) {
                    timer.stop();
                    live.stopAnimation();
                    fastCancel.set(true);
                }
            });
            showSection("live");
            timer.start();
        }

        private JPanel sidebar() {
            var side = new JPanel(new BorderLayout()) {
                @Override protected void paintComponent(Graphics paint) {
                    super.paintComponent(paint);
                    var g = (Graphics2D) paint.create();
                    g.setPaint(new GradientPaint(0, 0, new Color(0x304737), getWidth(), getHeight(), new Color(0x26392E)));
                    g.fillRect(0, 0, getWidth(), getHeight());
                    g.setColor(new Color(0x829179));
                    g.drawLine(19, 80, getWidth() - 21, 80);
                    g.dispose();
                }
            };
            side.setPreferredSize(new Dimension(227, 600));
            side.setBackground(View.NAV);
            side.setBorder(new EmptyBorder(20, 12, 15, 12));
            var wordmark = View.column();
            var name = View.label("QueueLab", 24, Font.BOLD, new Color(0xFFF0D3));
            name.setFont(new Font(Font.SERIF, Font.BOLD, 24));
            View.add(wordmark, name, 1);
            View.add(wordmark, View.label("PIZZERÍA FORNO", 10, Font.BOLD, new Color(0xD6BA8D)), 0);
            var brand = View.row(new JLabel(new ImageIcon(Brand.image(44))), wordmark);
            brand.setBorder(new EmptyBorder(0, 2, 28, 0));
            side.add(brand, BorderLayout.NORTH);
            var choices = View.column();
            for (Section section : SECTIONS) {
                var b = View.styledButton(section.title(), false, true, () -> showSection(section.key()));
                b.setHorizontalAlignment(SwingConstants.LEFT);
                b.setIcon(Brand.nav(section.key(), new Color(0xE9BE81)));
                b.setIconTextGap(10);
                b.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
                b.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
                navigation.put(section.key(), b);
                View.add(choices, b, 5);
            }
            side.add(choices);
            footer.setForeground(new Color(0xD7C3A4));
            footer.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
            footer.setBorder(new EmptyBorder(0, 9, 0, 0));
            side.add(footer, BorderLayout.SOUTH);
            return side;
        }

        private JPanel header() {
            var header = View.panel();
            header.setBorder(new EmptyBorder(12, 23, 0, 23));
            var title = View.column();
            View.add(title, current, 3);
            View.add(title, context, 0);
            header.add(title);
            var facts = View.panel();
            var model = View.column();
            View.add(model, headerModel, 1);
            View.add(model, headerState, 0);
            var clock = View.column();
            headerClock.setFont(new Font(Font.MONOSPACED, Font.BOLD, 17));
            headerClock.setIcon(Brand.nav("time", View.accent()));
            headerClock.setIconTextGap(7);
            View.add(clock, headerClock, 0);
            View.add(clock, View.hint("Reloj simulado"), 0);
            var metrics = new JPanel(new GridLayout(1, 2, 13, 0));
            metrics.setOpaque(false);
            metrics.add(model);
            metrics.add(clock);
            facts.add(View.card(metrics, 8));
            JPanel action = new JPanel(new GridBagLayout());
            action.setOpaque(false);
            action.add(settings);
            facts.add(action, BorderLayout.EAST);
            header.add(facts, BorderLayout.EAST);
            return header;
        }

        private void bindKeys(JPanel root) {
            root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), "run");
            root.getActionMap().put("run", new AbstractAction() {
                @Override public void actionPerformed(ActionEvent e) {
                    showSection("live");
                    if (mode == Mode.READY) start(); else togglePause();
                }
            });
            root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_F6, 0), "step");
            root.getActionMap().put("step", new AbstractAction() {
                @Override public void actionPerformed(ActionEvent e) { showSection("live"); step(); }
            });
        }

        void showSection(String key) {
            selected = key;
            for (Section s : SECTIONS) {
                boolean active = s.key().equals(key);
                navigation.get(s.key()).setSelected(active);
                if (active) current.setText(key.equals("live") ? "Pizzería Forno" : s.title());
            }
            context.setText(switch (key) {
                case "live" -> "Servicio de pedidos para llevar";
                case "stats" -> "Pedidos, tiempos y ocupación de cocina";
                case "birth" -> "Entradas y entregas por estado de ocupación";
                case "compare" -> "Escenarios con diferentes estaciones y cupos";
                case "reports" -> "Resultados de la pizzería";
                default -> "Teoría de colas aplicada a la pizzería";
            });
            ((CardLayout) pages.getLayout()).show(pages, key);
            refreshSelected();
            if (key.equals("birth")) SwingUtilities.invokeLater(() -> {
                if (selected.equals("birth")) births.revealDiagram();
            });
        }

        private void configure() {
            if (mode != Mode.READY && mode != Mode.DONE) return;
            var dialog = new JDialog(this, "Configuración de la corrida", Dialog.ModalityType.APPLICATION_MODAL);
            var form = new ConfigForm(configuration, config -> {
                dialog.dispose();
                apply(config);
            }, config -> {
                dialog.dispose();
                apply(config);
                start();
            });
            dialog.setDefaultCloseOperation(DISPOSE_ON_CLOSE);
            dialog.setContentPane(View.screen(form));
            dialog.setSize(900, 535);
            dialog.setMinimumSize(new Dimension(755, 460));
            dialog.setLocationRelativeTo(this);
            dialog.setVisible(true);
        }

        private void apply(Config config) {
            configuration = config;
            reset();
            showSection("live");
        }

        Config config() { return configuration; }
        private Config activeConfig() { return engine == null ? configuration : engine.config(); }

        void start() {
            if (mode != Mode.READY) return;
            startEngine();
            mode = Mode.RUNNING;
            updateLive();
        }

        private void startEngine() {
            engine = new Engine(configuration);
            visualEventCursor = 0;
            frozen = null;
            frozenReport = null;
            result = null;
            previousTick = System.nanoTime();
        }

        void togglePause() {
            if (mode == Mode.RUNNING) mode = Mode.PAUSED;
            else if (mode == Mode.PAUSED) {
                previousTick = System.nanoTime();
                mode = Mode.RUNNING;
            }
            updateLive();
        }

        void reset() {
            if (mode == Mode.FAST) return;
            mode = Mode.READY;
            engine = null;
            visualEventCursor = 0;
            frozen = null;
            frozenReport = null;
            result = null;
            playback = configuration.speed();
            live.clearRoom();
            footer.setText(" ");
            refreshSelected();
        }

        void finish() {
            if (mode != Mode.RUNNING && mode != Mode.PAUSED) return;
            engine.stop();
            complete(engine.snapshot(true));
        }

        void step() {
            if (mode == Mode.READY) {
                startEngine();
                mode = Mode.PAUSED;
            }
            if (mode != Mode.PAUSED) return;
            engine.step();
            if (engine.finished()) complete(engine.snapshot(true)); else updateLive();
        }

        void speed(double value) { playback = value; }

        void fast() {
            if (mode == Mode.FAST || mode == Mode.DONE) return;
            if (mode == Mode.READY) startEngine();
            frozen = engine.live();
            visualEventCursor = frozen.eventCursor();
            frozenReport = engine.snapshot(false);
            fastProgress = (int) (frozen.summary().time() / engine.config().duration() * 100);
            mode = Mode.FAST;
            fastCancel.set(false);
            Engine owned = engine;
            var worker = new SwingWorker<Run, Void>() {
                @Override protected Run doInBackground() {
                    while (!owned.finished() && !fastCancel.get()) {
                        owned.advance(owned.config().duration(), 1024);
                        setProgress(Math.min(100, (int) (owned.time() / owned.config().duration() * 100)));
                    }
                    return owned.finished() ? owned.snapshot(true) : null;
                }
                @Override protected void done() {
                    visualEventCursor = owned.eventCount();
                    mode = Mode.PAUSED;
                    frozen = null;
                    frozenReport = null;
                    try {
                        Run completed = get();
                        if (completed != null) complete(completed);
                        else footer.setText("Avance rápido en pausa");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } catch (ExecutionException ex) { error(ex.getCause()); }
                    refreshSelected();
                }
            };
            worker.addPropertyChangeListener(e -> {
                if ("progress".equals(e.getPropertyName()) && mode == Mode.FAST) {
                    fastProgress = (Integer) e.getNewValue();
                    if (selected.equals("live")) updateLive();
                }
            });
            worker.execute();
            updateLive();
        }

        void cancelFast() { fastCancel.set(true); }

        private void tick() {
            if (mode == Mode.RUNNING) {
                long now = System.nanoTime();
                double elapsed = Math.min(.2, (now - previousTick) / 1e9);
                previousTick = now;
                engine.advance(engine.time() + elapsed * 2 * playback, 1400);
                if (engine.finished()) { complete(engine.snapshot(true)); return; }
            }
            if (selected.equals("live") && (mode == Mode.RUNNING || mode == Mode.PAUSED)) updateLive();
            else if (mode == Mode.RUNNING) updateHeader(engine.time());
            if (mode == Mode.RUNNING && (selected.equals("stats") || selected.equals("birth"))
                    && System.nanoTime() - previousStatistics > 700_000_000L) {
                previousStatistics = System.nanoTime();
                refreshSelected();
            }
        }

        private void complete(Run run) {
            result = run;
            mode = Mode.DONE;
            footer.setText("Corrida finalizada");
            refreshSelected();
        }

        private void updateHeader(double time) {
            headerModel.setText(activeConfig().model().toString());
            headerClock.setText(Tables.clock(time));
            headerState.setText(switch (mode) {
                case READY -> "Listo para iniciar";
                case RUNNING -> "En ejecución";
                case PAUSED -> "En pausa";
                case FAST -> "Avance rápido";
                case DONE -> "Finalizada";
            });
            settings.setEnabled(mode == Mode.READY || mode == Mode.DONE);
            settings.setToolTipText(settings.isEnabled() ? "Parámetros y escenarios" : "Finaliza o reinicia la corrida para cambiar el modelo.");
        }

        private void updateLive() {
            Engine.Live frame = null;
            if (engine != null) {
                if (mode == Mode.FAST) frame = frozen;
                else {
                    frame = engine.live(visualEventCursor);
                    visualEventCursor = frame.eventCursor();
                }
            }
            updateHeader(frame == null ? 0 : frame.summary().time());
            live.refresh(frame, activeConfig(), mode, playback, fastProgress);
        }

        private Run smallRun() {
            if (result != null) return result;
            if (mode == Mode.FAST) return frozenReport;
            return engine == null ? null : engine.snapshot(false);
        }

        Run fullRun() {
            if (result != null) return result;
            return engine == null || mode == Mode.FAST ? null : engine.snapshot(true);
        }

        List<Comparison.Row> compared() { return compare.rows(); }

        private void refreshSelected() {
            updateHeader(engine == null ? 0 : mode == Mode.FAST ? frozen.summary().time() : engine.time());
            switch (selected) {
                case "live" -> updateLive();
                case "stats" -> stats.refresh(smallRun(), result == null && engine != null);
                case "birth" -> births.refresh(smallRun(), engine != null && mode != Mode.FAST ? engine.live().transition() : null);
                case "reports" -> reports.refresh(smallRun());
                default -> { }
            }
        }

        void openEvents() { showSection("stats"); stats.showEvents(); }

        void inspectClient(long id, Run.Status visual) {
            if (engine == null || mode == Mode.FAST) return;
            Run.Client c = engine.client(id);
            if (c == null) return;
            var detail = View.column();
            var shown = visual == null ? c.status() : visual;
            View.add(detail, View.chip(shown.toString(), shown == Run.Status.REJECTED ? View.RED : View.MINT), 11);
            View.add(detail, View.hint("Prioridad " + c.priority() + (c.server() > 0 ? " · Estación " + c.server() : "")), 10);
            var grid = new JPanel(new GridLayout(2, 3, 8, 8));
            grid.setOpaque(false);
            String[] fields = {"Llegada", "Inicio", "Fin", "Espera", "Preparación", "Total"};
            double[] timers = {c.arrival(), c.start(), c.finish(), c.waitTime(), c.serviceTime(), c.totalTime()};
            for (int i = 0; i < fields.length; i++) {
                grid.add(View.kpi(fields[i], View.value(Tables.shortNumber(timers[i])), "min"));
            }
            View.add(detail, grid, 2);
            detail.setPreferredSize(new Dimension(440, 215));
            JOptionPane.showMessageDialog(this, detail, "Pedido " + c.ticket(), JOptionPane.PLAIN_MESSAGE);
        }

        void inspectDesk(int id) {
            Engine.Live frame = engine == null ? null : mode == Mode.FAST ? frozen : engine.live();
            if (frame == null) { notice("Estación " + id + " disponible."); return; }
            var station = frame.servers().get(id - 1);
            var detail = View.column();
            View.add(detail, View.chip(station.client() == 0 ? "Libre" : "Preparando C-%03d".formatted(station.client()),
                    station.client() == 0 ? View.MINT : View.RED), 13);
            var grid = new JPanel(new GridLayout(1, 3, 8, 0));
            grid.setOpaque(false);
            grid.add(View.kpi("Ocupación", View.value(Tables.percent(station.utilization())), "media temporal"));
            grid.add(View.kpi("Preparación", View.value(Tables.shortNumber(station.busy())), "min ocupados"));
            grid.add(View.kpi("Entregados", View.value(Integer.toString(station.completed())), "pedidos completos"));
            View.add(detail, grid, 2);
            detail.setPreferredSize(new Dimension(420, 115));
            JOptionPane.showMessageDialog(this, detail, "Estación de cocina " + id, JOptionPane.PLAIN_MESSAGE);
        }

        void export(String type, String name, Write write) {
            var chooser = new JFileChooser();
            chooser.setDialogTitle("Exportar " + type.toUpperCase(Locale.ROOT));
            chooser.setFileFilter(new FileNameExtensionFilter(type.toUpperCase(Locale.ROOT), type));
            chooser.setSelectedFile(new File(name + "." + type));
            if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
            Path selectedFile = chooser.getSelectedFile().toPath();
            Path file = selectedFile.toString().toLowerCase(Locale.ROOT).endsWith("." + type)
                    ? selectedFile : selectedFile.resolveSibling(selectedFile.getFileName() + "." + type);
            if (Files.exists(file) && JOptionPane.showConfirmDialog(this, "¿Reemplazar «" + file.getFileName() + "»?",
                    "Archivo existente", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
            footer.setText("Exportando " + type.toUpperCase(Locale.ROOT) + "…");
            new SwingWorker<Void, Void>() {
                @Override protected Void doInBackground() throws IOException { write.run(file); return null; }
                @Override protected void done() {
                    try {
                        get();
                        footer.setText("Exportación completada");
                        notice("Archivo guardado en\n" + file.toAbsolutePath());
                    } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    catch (ExecutionException ex) { error(ex.getCause()); }
                }
            }.execute();
        }

        void refreshReport() { reports.refresh(smallRun()); }
        void notice(String message) { JOptionPane.showMessageDialog(this, message, "QueueLab", JOptionPane.INFORMATION_MESSAGE); }

        private void error(Throwable error) {
            footer.setText("Operación interrumpida");
            JOptionPane.showMessageDialog(this, "No se pudo completar la operación.\n" + error.getMessage(),
                    "QueueLab", JOptionPane.ERROR_MESSAGE);
        }
    }
}
