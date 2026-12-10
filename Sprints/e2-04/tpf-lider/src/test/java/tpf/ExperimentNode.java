package tpf;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Líder sem Discord, com as mesmas classes de produção. Só usado em processos de ensaio. */
public final class ExperimentNode {
    public static void main(String[] args) throws Exception {
        Path pasta = Path.of(".");
        boolean recuperar = Files.exists(pasta.resolve("master.key")) && Files.notExists(pasta.resolve("catalogo.txt"));
        byte[] key = MasterKey.loadOrCreate(pasta.resolve("master.key"));
        try (var leader = new LeaderReplication(pasta, new InetSocketAddress("127.0.0.1", Wire.PORTO),
                LeaderReplication.Opcoes.wire(), LeaderReplication::agoraMs, key, recuperar)) {
            leader.start();
            try (var arquivo = new Arquivo(pasta, key, leader.eventos, leader::chunkPublicado, leader.catalog::ultimoLsn)) {
                leader.iniciarManutencao();
                System.out.println("READY");
                var busy = new AtomicBoolean();
                var input = new BufferedReader(new InputStreamReader(System.in));
                for (String line; (line = input.readLine()) != null;) {
                    String[] c = line.split(" ");
                    switch (c[0]) {
                        case "TOKEN" -> System.out.println(leader.hub.gerarToken());
                        case "BURST" -> {
                            if (!busy.compareAndSet(false, true)) throw new IllegalStateException("Rajada em curso");
                            int n = Integer.parseInt(c[1]), intervalo = Integer.parseInt(c[2]);
                            Thread t = new Thread(() -> {
                                long inicio = System.nanoTime();
                                long[] latencias = new long[n];
                                try {
                                    for (int i = 0; i < n; i++) {
                                        long t0 = System.nanoTime();
                                        arquivo.registar("ensaio", "arquivo", "Registo sintético " + i + " " + "x".repeat(512));
                                        latencias[i] = System.nanoTime() - t0;
                                        if (intervalo > 0) Thread.sleep(intervalo);
                                    }
                                    long total = System.nanoTime() - inicio;
                                    java.util.Arrays.sort(latencias);
                                    Files.writeString(pasta.resolve("desempenho.csv"), n + ";" + intervalo + ";" + total / 1_000_000
                                            + ";" + latencias[n / 2] / 1000 + ";" + latencias[Math.min(n - 1, (int) (n * 0.95))] / 1000
                                            + ";" + String.format(java.util.Locale.ROOT, "%.3f", n * 1_000_000_000.0 / total) + "\n",
                                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                                } catch (Exception e) { e.printStackTrace(); }
                                finally { busy.set(false); }
                            });
                            t.setDaemon(true); t.start(); System.out.println("OK");
                        }
                        case "BUSY" -> System.out.println(busy.get());
                        case "R" -> { leader.configurarR(Integer.parseInt(c[1])); System.out.println("OK"); }
                        case "SEAL" -> { arquivo.prepararEncerramento(); leader.aguardarEscritas(); System.out.println("OK"); }
                        case "STATUS" -> System.out.println(leader.estado().replace('\n', '|'));
                        case "LIVE" -> System.out.println(leader.registry.snapshot().stream().filter(r -> r.estado() == HeartbeatMonitor.Estado.VIVA).count());
                        case "CHECK" -> {
                            int alvo = Integer.parseInt(c[1]);
                            System.out.println(!leader.catalog.snapshot().isEmpty() && leader.catalog.snapshot().stream().allMatch(e ->
                                    e.estado() == EntradaCatalogo.Estado.DURAVEL && leader.catalog.copiasNaoMortas(e.chunkId(), leader.registry).size() == alvo));
                        }
                        case "AUDIT" -> {
                            for (var r : leader.registry.snapshot()) leader.registry.onRtt(r.id(), r.id().equals(c[1]) ? 0 : 500);
                            var result = leader.recovery.recuperarDetalhado(Long.parseLong(c[2]), Long.parseLong(c[3]));
                            System.out.println("RECUPERADOS " + result.registos().size());
                        }
                        default -> throw new IllegalArgumentException(line);
                    }
                }
            }
        }
    }
}
