# Sprint E2-03 · Comunicação líder–réplicas

O líder conserva o caminho de escrita do E2-02. O Discord recebe o LSN depois de o líder forçar o registo para disco. Quando o chunk fecha por tempo ou tamanho, o líder grava o par `.hdr` e `.bin`, adiciona uma entrada `SELADO` ao catálogo e inicia a escrita replicada por WebSocket. A [issue #22](https://github.com/cunhaestgv/SD-2026-2027/issues/22) define o sprint.

- [Demonstração 3D](demonstracao-3d.html) abre diretamente num navegador. Simula quatro cenários com os valores predefinidos.
- [Guia para a defesa e roadmap](DEFESA-E-ROADMAP.md) explica as decisões e dá um guião de apresentação.

## Compilar e executar

Usa Java 17 ou superior. Corre o Maven Wrapper a partir de `Sprints/E2-03` no PowerShell.

~~~powershell
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java' }
& $java -version
.\mvnw.cmd verify
~~~

Em Linux ou macOS, o comando de compilação é `./mvnw verify`. O Maven cria um JAR executável em cada aplicação.

### Líder

A aplicação Discord deve estar instalada no servidor de teste com os scopes `bot` e `applications.commands` e o **Message Content Intent** ativo. O bot precisa de aceder ao canal `#arquivo`. Define o cargo `admin-arquivo` para quem vai gerar tokens, revogar réplicas ou fazer rajadas.

Abre um terminal PowerShell em `Sprints/E2-03` para configurar e iniciar o líder.

~~~powershell
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java' }
$liderJar = (Resolve-Path 'tpf-lider/target/tpf-lider-1.0-SNAPSHOT-app.jar').Path
$env:GUILD_ID = Read-Host 'ID do servidor Discord'
$segredo = Read-Host 'Token do LeaderBot' -AsSecureString
$env:DISCORD_TOKEN = [System.Net.NetworkCredential]::new('', $segredo).Password
New-Item -ItemType Directory -Force .run/lider | Out-Null
Push-Location .run/lider
try {
    & $java -jar $liderJar
} finally {
    Pop-Location
    Remove-Item Env:DISCORD_TOKEN
    Remove-Variable segredo
}
~~~

Reutiliza a mesma pasta de trabalho para conservar `master.key`, `registos.log`, `selados/`, `replicas.txt`, `catalogo.txt` e `eventos-lider.txt`. A chave mestra e o registo de origem ficam nessa pasta.

### Réplicas

No Discord, executa `/replica-token` uma vez por novo ID. A resposta é efémera. Entrega o token à pessoa que vai arrancar a réplica. Cada ID usa de 1 a 64 caracteres ASCII alfanuméricos, hífen ou underscore e começa por letra ou número.

Abre um terminal por réplica em `Sprints/E2-03` e repete os comandos com IDs e tokens diferentes. Para reproduzir a experiência com três cópias, usa `r1`, `r2` e `r3`.

~~~powershell
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java' }
$replicaJar = (Resolve-Path 'tpf-replica/target/tpf-replica-1.0-SNAPSHOT-app.jar').Path
$id = Read-Host 'ID da réplica'
$url = 'ws://127.0.0.1:8765'
$quota = 8000000
$token = Read-Host 'Token de registo'
New-Item -ItemType Directory -Force ".run/$id" | Out-Null
Push-Location ".run/$id"
try {
    & $java -jar $replicaJar $id $url $quota $token
} finally {
    Pop-Location
    Remove-Variable token
}
~~~

A ligação local usa `ws://`. Para ligações através de uma rede não confiável, usa um terminador TLS com suporte de WebSocket à frente do hub e aponta a réplica para `wss://`. O token é passado em texto na mensagem de primeiro registo.

Nos arranques seguintes, mantém a pasta e executa `& $java -jar $replicaJar $id $url $quota` dentro de `.run/<id>`. A identidade privada em PKCS#8 e pública em X.509 é reutilizada. A quota contabiliza os ficheiros `.bin`. Os eventos são guardados em `dados-<id>/eventos-<id>.txt`.

### Comandos Discord

| Comando | Resultado |
| --- | --- |
| `/registar texto` ou mensagem humana em `#arquivo` | Regista localmente e responde com o LSN após escrita durável no líder. |
| `/rajada n intervaloms` | Produz registos de teste em segundo plano. Requer `admin-arquivo`. |
| `/estado` | Mostra ocupação, estado e número de chunks por réplica. Resume chunks `SELADO`, `DURAVEL` e subreplicados. Para respostas longas, o detalhe segue em `estado.txt`. |
| `/replica-token` | Emite um token descartável, válido durante 10 minutos por omissão. Requer `admin-arquivo` e responde de forma efémera. |
| `/replica-remover id` | Revoga a chave, fecha a ligação e retira a réplica das próximas colocações. Requer `admin-arquivo`. |
| `/config r n` e `/recuperar de ate` | Mantêm as respostas provisórias do E2-02. |

### Parâmetros

Passa as propriedades antes de `-jar`, por exemplo `& $java '-Dtpf.porto=9000' -jar $liderJar`.

| Propriedade JVM | Valor predefinido | Efeito |
| --- | ---: | --- |
| `tpf.porto` | 8765 | Porta do hub |
| `tpf.periodo.hb.ms` | 2000 | Período de heartbeat |
| `tpf.suspeita.ms` | 6000 | Tempo sem heartbeat para passar a `SUSPEITA` |
| `tpf.morta.ms` | 10000 | Tempo sem heartbeat para passar a `MORTA` |
| `tpf.token.validade.ms` | 600000 | Validade do token |
| `tpf.r` | 3 | Número alvo de cópias |
| `tpf.w.min` | 2 | Mínimo absoluto de ACKs |
| `tpf.ack.timeout.ms` | 4000 | Prazo de uma ronda |
| `tpf.max.rondas` | 3 | Número total de rondas, incluindo a primeira |
| `tpf.margem.bytes` | 65536 | Capacidade livre adicional exigida |
| `tpf.alfa` | 1.0 | Expoente do peso das capacidades |
| `tpf.backoff.min.ms` | 1000 | Menor intervalo de religação |
| `tpf.backoff.max.ms` | 30000 | Maior intervalo de religação |
| `tpf.chunk.max.bytes` | 65536 | Limite de selagem local por tamanho |
| `tpf.pad.bytes` | 4096 | Múltiplo do padding |
| `tpf.selagem.ms` | 5000 | Prazo de selagem local |

## Protocolo

Cada mensagem de aplicação WebSocket é texto UTF-8. Os campos são separados por `;` e os campos binários são Base64. O hub percorre `NOVA → DESAFIADA → AUTENTICADA`. Um erro de ordem, prova ou tópico fecha a ligação com código WebSocket 1008 e gera `ERRO`.

| Sentido | Mensagem | Significado |
| --- | --- | --- |
| Réplica → hub | `OLA;<id>;<chavePublicaB64>;<token>` | Primeiro registo com a chave pública X.509 |
| Réplica → hub | `OLA;<id>` | Religação com uma identidade persistida |
| Hub → réplica | `DESAFIO;<nonceB64>` | 32 bytes de `SecureRandom`, de uso único nessa ligação |
| Réplica → hub | `PROVA;<id>;<assinaturaB64>` | Assinatura Ed25519 de `tpf-registo\|<id>\|<nonceB64>` em UTF-8 |
| Réplica → hub | `SUB;tpf-r-<id>` | Inscreve-se no seu tópico privado |
| Réplica → hub | `SUB;tpf-ctl` | Inscreve-se no controlo comum, reservado a um sprint seguinte |
| Réplica → líder via hub | `PUB;tpf-lider;HB;<id>;<usados>;<quota>` | Reporta ocupação em bytes e atualiza o instante do último heartbeat |
| Réplica → líder via hub | `PUB;tpf-lider;INVENTARIO;<id>;<chunkId1>,<chunkId2>,...` | Reporta todos os pares `.bin` e `.hdr` no início da ligação. O campo fica vazio quando não existem. |
| Hub → réplica | `STORE;<chunkId>;<hdrB64>;<binB64>` | Envia o cabeçalho e a cifra ao tópico privado |
| Réplica → líder via hub | `PUB;tpf-lider;ACK;<id>;<chunkId>;<sha256>` | Confirma a cópia depois da validação e escrita |

O primeiro registo só consome o token após validar a prova e gravar `replicas.txt` atomicamente. Uma tentativa inválida deixa o token disponível até expirar. Uma nova ligação autenticada substitui a sessão anterior do mesmo ID. A réplica usa um Ping/Pong WebSocket após a prova e as subscrições para confirmar que a sessão avançou antes de enviar o inventário e os heartbeats. O backoff dobra até ao limite e regressa ao mínimo após uma ligação confirmada.

O hub entrega as publicações para `tpf-lider` com o ID autenticado da sessão. Cada `STORE` é recebido apenas por sessões inscritas no tópico de destino. O líder verifica também o ID declarado, o SHA-256 e a reserva pendente para aquele envio.

## Escrita e catálogo

1. A selagem do E2-02 conserva AES-256-GCM, DEK derivada por HKDF-SHA256 e ID calculado sobre o `.bin` com a tag GCM. O cabeçalho público contém `1;saltBase64;nonceBase64`. A réplica recebe somente esse cabeçalho e a cifra.
2. Em `reserveAndChoose`, as réplicas `VIVA` e `SUSPEITA` são elegíveis quando `quota - usados - reservados ≥ tamanho + margem`. A escolha pondera por `livre^α / -ln(u)`, em que `u` vem dos primeiros 53 bits de `SHA-256(chunkId + "|" + replicaId)`. O código ordena pela pontuação no domínio logarítmico e desempata pelo ID.
3. A réplica valida o hash e grava primeiro o cabeçalho e depois o binário. Cada ficheiro passa por um temporário sincronizado e um `ATOMIC_MOVE`. Um par existente pode ser confirmado sem nova escrita. Uma quota insuficiente produz `QUOTA`.
4. O líder só conta confirmações distintas de envios pendentes. Depois de gravar o catálogo, transfere a reserva para bytes usados. Um heartbeat posterior repõe a ocupação reportada pela réplica. A réplica serializa os envios, de forma a publicar o ACK antes de um heartbeat que inclua os bytes da mesma escrita.
5. Aos `max(W_MIN, floor(R/2)+1)` ACKs, o chunk passa para `DURAVEL`. A escrita continua até confirmar R cópias ou esgotar as rondas. Um timeout liberta reservas pendentes e a ronda seguinte exclui os IDs já tentados. ACKs após o prazo deixaram de ter um envio pendente e são rejeitados.

O catálogo usa uma linha UTF-8 por chunk, no formato `chunkId;lsnDe;lsnAte;tamanho;replicas;estado`. `replicas` contém os IDs confirmados, separados por vírgula. `tamanho` mede os bytes do `.bin`, já com a tag. A gravação publica um instantâneo completo por `ATOMIC_MOVE` e só depois altera o estado em memória. Ao reiniciar, o líder carrega o catálogo e inclui como `SELADO` os chunks locais encontrados sem entrada. O inventário é registado em eventos. O manifesto, a reparação de cópias, a convergência após mudar R, `DELETE`, posse, `FETCH`, recuperação remota e `ArquivoCheck` pertencem a sprints seguintes.

Num encerramento normal, o líder sela o chunk pendente e aguarda as rondas em curso até ao limite calculado a partir de `ACK_TIMEOUT_MS` e `MAX_RONDAS`.

### Concorrência

| Estrutura | Threads e sincronização |
| --- | --- |
| `Arquivo` | Callbacks JDA, rajada e temporizador de selagem. O mesmo monitor serializa a atribuição de LSN, o log e a selagem. A rotina assíncrona de envio começa depois da publicação local. |
| `PubSubHub` | Workers WebSocket e comandos Discord. Um monitor serializa chaves, sessões e tokens. O encaminhamento de saída lê subscrições concorrentes e o fecho do socket ocorre fora do monitor da autenticação. |
| `ReplicaRegistry` | WebSocket, temporizador de replicação e `/estado`. O mesmo monitor cobre atualizações por heartbeat, seleção, reserva, confirmação, libertação e snapshots. |
| `Catalog` | Selagem, recebimento de ACK e `/estado`. Métodos sincronizados protegem a leitura e a publicação atómica. Entradas e resumos devolvidos são imutáveis. |
| `ReplicationCoordinator` | Um executor agenda rondas e callbacks WebSocket processam ACK. O monitor do coordenador serializa o estado de cada escrita, incluindo o timeout. A publicação no hub usa as subscrições concorrentes e pode acontecer enquanto a autenticação está ocupada. |
| `ReplicaService` | Callback do WebSocket e heartbeat periódico. São serializados por sessão, incluindo o armazenamento e o envio de ACK. Um lock de ficheiro protege o diretório de uma réplica contra outro processo local. |

### Questões da defesa

1. **Token e chave.** Ed25519 prova que o cliente tem a chave privada. Na primeira ligação, qualquer cliente pode gerar um par. O token associa a criação da identidade à autorização de um administrador. Quem obtiver um token ainda válido pode gastá-lo primeiro, registando uma chave própria. A prova de uma réplica já conhecida continua a exigir a chave privada correspondente.
2. **Prefixo e ID.** O prefixo reserva a assinatura para o domínio do registo. O ID vincula a prova à identidade pedida. O nonce fresco torna a prova de uma sessão inútil numa sessão posterior.
3. **Reserva atómica.** Se só houver 100 bytes livres e dois chunks de 60 lerem os 100 antes de qualquer reserva, ambos escolhem a réplica e comprometem 120. Com escolha e reserva no mesmo monitor, o segundo vê 40 livres. No ACK, mover a reserva para usados mantém esses 40.
4. **Maioria e mínimo.** `W_MIN` impõe um número absoluto de cópias. A maioria sobe com R. Com R=5 e W_MIN=2, são necessários 3 ACKs. Uma única cópia pode perder-se com a falha de uma réplica. Exigir R ACKs aumenta a dependência da réplica mais lenta e impede atingir durabilidade quando falta um destino.
5. **Imutabilidade.** Há um único líder a escrever. Um ID corresponde, na prática, a um único conteúdo cifrado porque deriva do hash. A maioria mede quantas réplicas confirmaram os mesmos bytes. O sprint dispensa votação para resolver versões concorrentes entre escritores.
6. **Peso.** Com α=0, todos os candidatos elegíveis têm peso 1. O espaço livre continua a determinar quem passa o filtro de margem. Com α=1, o peso é proporcional ao espaço livre. Com α=2, a preferência pelas maiores capacidades aumenta.
7. **ACK após o disco.** Um ACK prematuro permitiria ao líder contar uma cópia ainda incompleta. Sincronizar o temporário e publicar cada nome atomicamente impede que apareça um ficheiro final truncado. O ACK só é emitido quando o par está publicado.
8. **Identidade do ACK.** O campo `id` é texto fornecido pelo cliente. O ID da sessão vem da prova verificada pelo hub. Compará-los e verificar o envio pendente impede que uma réplica conte por outra ou confirme um chunk que lhe não foi enviado.

## Experiências

- `verify` testa autenticação, tokens expirados e reutilizados, nonce e ID da prova, permissões de tópicos, revogação, recuperação, backoff, reserva concorrente, quotas, escrita replicada e ACK inválido. Os testes Discord usam Mockito. A integração de réplica liga clientes WebSocket ao hub em loopback e usa pastas temporárias.
- A tabela mostra a distribuição medida em 10 000 chunks para as quotas de 8, 2, 4 e 6 MB.

| α | 8 MB | 2 MB | 4 MB | 6 MB |
| ---: | ---: | ---: | ---: | ---: |
| 0 | 25,07% | 24,58% | 24,70% | 25,65% |
| 1 | 40,16% | 9,93% | 19,83% | 30,08% |
| 2 | 53,10% | 3,31% | 13,08% | 30,51% |

- No Discord, faz `/rajada n:50 intervaloms:0` com três réplicas `VIVA`. Espera pela selagem, executa `/estado` e verifica o catálogo. Com duas réplicas elegíveis, espera `DURAVEL` e 2/3. Com uma, espera `SELADO` e 1/3. Para distinguir cópias de chunks novos das cópias anteriores, usa os LSN e os IDs em `catalogo.txt`.
- Confirma o hash num `.bin` com `Get-FileHash -Algorithm SHA256 <ficheiro.bin>`. Em cada réplica deve corresponder ao nome do ficheiro. Para observar a religação, desliga o líder e lê os eventos `RELIGAR`. Depois de relançar o líder, confirma `LIGADO` na réplica e `INVENTARIO` no líder.
