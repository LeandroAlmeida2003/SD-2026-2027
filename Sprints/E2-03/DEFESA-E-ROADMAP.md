# Defesa do Sprint E2-03

## Primeira leitura · O que é que construímos?

Imagina que escreves **Entrega feita** no Discord. O sistema guarda essa mensagem no disco do **líder** e responde com um número, por exemplo **LSN 42**. Esse número identifica a posição do registo no log. A escrita no líder já está confirmada e a mensagem pode continuar à espera de entrar num ficheiro fechado.

O líder junta vários registos num **chunk**, isto é, um bloco que pode guardar e enviar como uma unidade. Quando o fecha, cifra o conteúdo e grava-o no disco. A partir desse momento, trabalha sempre com os mesmos bytes daquele chunk.

No E2-03, o líder tenta colocar uma cópia desses bytes em **três réplicas**. Cada réplica é um programa independente com armazenamento próprio. O **hub WebSocket**, dentro do processo do líder, encaminha mensagens através de ligações que ficam abertas e permitem enviar e receber dados. O **catálogo**, também no líder, diz quais as réplicas que já confirmaram uma cópia de cada chunk.

| Nome | O que deves imaginar | Exemplo |
| --- | --- | --- |
| **LSN** | Número de ordem de um registo no líder | O registo 42 |
| **Chunk** | Bloco fechado com vários registos cifrados em conjunto | Do LSN 1 ao 42 |
| **ID do chunk** | Identificador calculado a partir dos bytes cifrados | SHA-256 do `.bin`, abreviado como `abc…` na simulação |
| **STORE** | Pedido do líder para guardar uma cópia | «Réplica A, guarda este chunk» |
| **ACK** | Confirmação de uma réplica depois de guardar a cópia | «A réplica A guardou o chunk `abc…`» |
| **Quota** | Limite de armazenamento da réplica | Uma réplica pode guardar até 8 MB de `.bin` |
| **Heartbeat** | Sinal periódico da réplica para o líder | «Estou a comunicar, uso 2 MB de uma quota de 8 MB» |
| **Catálogo** | Índice das cópias confirmadas, por chunk | `abc…` tem cópias em A e B |

Segue as setas para acompanhar a escrita local e a replicação.

~~~text
Discord → líder grava o registo no log → Discord recebe o LSN
                         ↓
              líder fecha e cifra o chunk
                         ↓
              catálogo abre entrada SELADO
                         ↓
         líder escolhe destinos e reserva espaço
                         ↓
            hub envia STORE às réplicas
                         ↓
       réplicas validam, gravam e mandam ACKs
                         ↓
          catálogo atualiza as cópias e o estado
~~~

Há **duas confirmações em momentos diferentes**. O **LSN** confirma um registo no disco do líder. O **ACK** confirma uma cópia de um chunk no disco de uma réplica. Com os valores predefinidos, é ao **segundo ACK válido**, de uma segunda réplica, que o chunk passa para `DURAVEL`. O terceiro completa as três cópias pretendidas.

## Guião de apresentação · O que mostrar e o que dizer

Abre a demonstração 3D no cenário **Três réplicas vivas**. Usa **Avançar** e os botões da cronologia para controlar o ritmo. O guião principal dá para cerca de 7 a 9 minutos a falar com pausas. As falas são exemplos completos para poderes ensaiar. [Abrir demonstração 3D](demonstracao-3d.html)

### 1 · Abertura

**Mostra** a cena inicial. Aponta para o líder e para as réplicas A, B e C.

> «Vou mostrar o que acontece depois de alguém registar uma mensagem no Discord. No E2-02 já conseguíamos guardar o registo no líder e cifrar um conjunto de registos num chunk. Neste sprint acrescentámos a comunicação com réplicas, a escolha de onde guardar o chunk e a confirmação de que a cópia foi gravada. Nesta simulação vou acompanhar um único chunk desde o registo até às três cópias.»

### 2 · Registo local

**Mostra** a etapa **Registo local**. Aponta para `lsn=42` no painel.

> «Uma mensagem chega ao líder. O líder dá-lhe o próximo LSN, que é o número de ordem no log. Neste exemplo recebe o 42. A linha é acrescentada ao ficheiro `registos.log` e a escrita é forçada para disco antes de o Discord receber o número. Nesta altura o utilizador tem a confirmação de que o registo ficou guardado localmente. A replicação começa depois de o chunk ser fechado.»

**Se te perguntarem como** · `Arquivo.registar` usa `FileChannel.force(true)` antes de devolver o LSN. A atribuição do número e a escrita passam pela mesma secção sincronizada. Assim dois pedidos que chegam ao mesmo tempo recebem números diferentes.

### 3 · Selagem do chunk

**Avança** para **Selagem**. Mostra o bloco no líder e o painel com `SELADO` e `0 / 3`.

> «O líder agrupa os registos até atingir o limite de tamanho ou até decorrer o prazo de selagem, que por omissão é de cinco segundos. Depois fecha e cifra o grupo. Cria dois ficheiros. O `.bin` tem os bytes cifrados. O `.hdr` guarda os metadados para abrir o chunk. O SHA-256 do `.bin` é o ID do chunk, por isso o líder e a réplica podem comparar o conteúdo esperado. O catálogo começa em `SELADO`, com zero cópias confirmadas.»

**Se te perguntarem o que viaja** · Viajam o ID, o cabeçalho e a cifra. A chave mestra e o log de origem ficam no líder. A réplica consegue calcular o hash e guardar os ficheiros com os dados que recebe.

### 4 · Como é que uma réplica fica disponível?

**Faz uma pausa** na mesma etapa e aponta para o hub e para as réplicas. Esta conversa explica uma ligação que aconteceu antes do envio do chunk.

> «Para receber pedidos, cada réplica abre um WebSocket com o hub. No primeiro registo, um administrador gera um token de uso único no Discord. A réplica apresenta o token e a chave pública. O hub envia um desafio aleatório, a réplica assina com a sua chave privada Ed25519 e o hub verifica a assinatura. Só depois de uma prova válida é que o hub grava a chave e consome o token. Numa ligação posterior, a réplica usa o mesmo ID e assina um novo desafio com a chave que guardou.»

> «Depois de entrar, a réplica subscreve o seu tópico, que é o endereço usado pelo hub para encaminhar pedidos para ela. Envia logo a lista de chunks que encontrou no disco e passa a mandar heartbeats. São mensagens periódicas com a ocupação e a quota. Assim o líder consegue acompanhar quando a réplica comunicou pela última vez e quanto espaço declarou.»

**Se te perguntarem pelas mensagens** · `OLA → DESAFIO → PROVA → SUB`. O tópico `tpf-r-<id>` recebe pedidos dirigidos àquela réplica. Os heartbeats, o inventário e os ACKs seguem para `tpf-lider`.

### 5 · Escolha dos destinos e envio de STORE

**Avança** para **STORE**. Segue os pedidos a azul que saem do líder.

> «O líder quer três destinos distintos. Primeiro faz um filtro de capacidade. A conta é a quota, menos os bytes usados, menos o espaço já reservado para outros envios. Só entram réplicas que tenham espaço para este chunk e para a margem configurada. Depois aplica rendezvous hashing ponderado. Para cada par de chunk e réplica calcula uma pontuação. Com os mesmos dados a ordem é a mesma. Com mais espaço livre, a réplica tende a ficar mais vezes nas primeiras posições quando olhamos para muitos chunks.»

> «Escolher e reservar é uma operação só. Por exemplo, imagina 100 bytes disponíveis para novos chunks, já depois da margem. Se dois pedidos de 60 virem os mesmos 100, podem comprometer 120. Com a reserva feita no momento da escolha, o segundo pedido já vê só 40. Depois de reservar, o líder envia um `STORE` a cada destino escolhido.»

**Se te pedirem um resultado da medição** · Com α igual a 1 e quotas de 8, 2, 4 e 6 MB, a réplica de 8 MB ficou em primeiro em **40,16%** dos 10 000 casos. A de 2 MB ficou em primeiro em **9,93%**. Cada chunk tem a sua ordem.

### 6 · Primeiro ACK

**Avança** para **ACK da réplica A**. Aponta para `1 / 3` e para `SELADO`.

> «Quando recebe o `STORE`, a réplica verifica o SHA-256 e confirma que tem quota. Grava primeiro o cabeçalho e depois o binário. Cada ficheiro é escrito num temporário e publicado por mudança atómica de nome. O ACK só sai depois de o par estar publicado. O líder verifica se foi a réplica certa a responder, se o hash coincide com o ID e se havia um envio pendente para ela. Com o primeiro ACK ficou confirmada uma cópia. O chunk continua em `SELADO`.»

**Se te perguntarem pela reserva** · O ACK válido passa os bytes de `reservados` para `usados`. Assim o líder continua a contabilizar esses bytes enquanto espera pelo próximo heartbeat da réplica.

### 7 · Segundo ACK · O momento principal

**Avança** para **ACK da réplica B**. Faz uma pausa e mostra ao mesmo tempo `2 / 3`, `DURAVEL` e **Subreplicado · Sim**.

> «Agora temos duas confirmações de réplicas diferentes. O alvo R é três. O mínimo absoluto W_MIN é dois e a maioria de três também é dois. Por isso, neste momento o catálogo muda para `DURAVEL`. Ao mesmo tempo, continua a indicar subreplicação, porque o alvo ainda é três e só confirmámos duas cópias. A durabilidade responde à pergunta “já tenho confirmações suficientes?”. A subreplicação responde à pergunta “já cheguei ao número de cópias que queria?”.»

**Se te pedirem a conta** · `ACKs necessários = max(W_MIN, floor(R/2) + 1)`. Se R passar para cinco e W_MIN ficar em dois, são precisos **três ACKs** para durabilidade e **cinco** para completar o alvo.

### 8 · Terceiro ACK

**Avança** para **ACK da réplica C**. Compara os valores com o painel anterior.

> «A terceira réplica confirma a sua cópia. O chunk já era `DURAVEL` antes deste ACK. Agora chegámos a três de três e a indicação de subreplicação desaparece. O catálogo guarda os IDs A, B e C como destinos confirmados.»

### 9 · ACK inválido e nova ronda

**Muda** o seletor para **ACK inválido e nova ronda**. Na cronologia, clica em **ACK rejeitado**. Depois avança para **Nova ronda** e **ACK da réplica D**.

> «Neste exemplo há quatro réplicas disponíveis. A, B e C são escolhidas para a primeira ronda. A e B respondem corretamente e o líder já tem duas cópias confirmadas. C responde com um hash diferente do ID esperado. O líder regista a rejeição e o contador mantém-se em duas.»

> «Quando acaba o prazo da ronda, que por omissão é de quatro segundos, o líder liberta a reserva pendente e procura apenas a cópia que falta. Exclui as réplicas que já tentou e envia o chunk para D. Quando D confirma, o catálogo fica com A, B e D. Há até três rondas no total, incluindo a primeira.»

**Se te perguntarem por outros ACKs rejeitados** · Um ACK também é rejeitado se declarar um ID diferente da sessão autenticada ou se a réplica já não tiver um `STORE` pendente para aquele chunk. Estas condições cobrem uma resposta em nome de outra réplica, uma repetição e uma confirmação fora da ronda.

### 10 · Uma ou duas réplicas, se houver tempo

**Muda** para **Duas réplicas vivas** e clica em **Rondas esgotadas**. Repete com **Uma réplica viva**.

> «Com duas réplicas que confirmam, o resultado é `DURAVEL`, com duas de três cópias. Com uma só confirmação, fica `SELADO`, com uma de três. Nos dois casos houve subreplicação, porque o alvo é o mesmo.»

### 11 · Encerramento

**Mostra** novamente o painel do catálogo ou aponta para o ficheiro `catalogo.txt` se tiveres o bot a correr.

> «O líder guarda em disco o intervalo de LSN do chunk, o tamanho, as réplicas confirmadas e o estado. Volta a carregar esse catálogo quando reinicia. Os heartbeats acompanham se a réplica está disponível e o inventário mostra os chunks que encontrou à entrada. Neste sprint implementámos o caminho de escrita replicada. A recuperação a partir das réplicas e a reparação de cópias depois de uma falha ficam para os sprints seguintes.»

## Perguntas técnicas que deves saber responder

### Identidade, cifra e integridade

**Para que servem Ed25519, AES-GCM e SHA-256?**

«Ed25519 é a assinatura que prova a identidade da réplica. AES-256-GCM é a cifra que protege o conteúdo do chunk. SHA-256 calcula um identificador dos bytes cifrados, que a réplica consegue comparar sem abrir o conteúdo.»

**Porquê o token e o desafio?**

«O token autoriza a primeira inscrição de uma chave. Uma chave Ed25519, por si só, pode ser gerada por qualquer pessoa. O desafio fresco serve para provar que a réplica tem a chave privada agora. Ela assina `tpf-registo|id|nonceBase64`, o que liga a assinatura ao protocolo, ao ID e a esta sessão. Uma assinatura antiga foi feita para outro nonce. Se alguém obtiver um token ainda válido, pode gastá-lo primeiro num novo registo. O transporte TLS protege o token em trânsito quando usamos `wss://`.»

**O que vai dentro de cada ficheiro e onde está a chave?**

«O `.hdr` tem versão da chave, salt e nonce da cifra. O `.bin` tem o conteúdo cifrado e a tag GCM, que permite ao líder verificar se o conteúdo e os metadados autenticados continuam íntegros ao abrir o chunk. O líder deriva uma chave por chunk através de HKDF-SHA256, usando a chave mestra e o salt. A réplica só recebe o cabeçalho e o binário. Base64 é a representação usada para transportar bytes em mensagens de texto. A confidencialidade vem da cifra.»

### Disponibilidade, escolha e concorrência

**Quando é que uma réplica muda de estado?**

«O heartbeat vem a cada dois segundos por omissão. Se o líder passar seis segundos desde o último heartbeat, marca `SUSPEITA`. Aos dez segundos marca `MORTA`. Um heartbeat válido muda o estado para `VIVA`. Uma réplica suspeita ainda pode ser candidata se tiver capacidade. Uma morta fica fora da colocação. A réplica tenta religar com esperas que começam em um segundo e duplicam até trinta segundos. Depois de uma ligação bem-sucedida volta ao intervalo inicial.»

**Como calculas a pontuação?**

«Faço SHA-256 de `chunkId|replicaId` e transformo os primeiros 53 bits em um número `u` entre zero e um. A pontuação é `livre^α / -ln(u)`. Ordeno da maior para a menor e escolho até ao número de cópias em falta. Com α igual a zero, todos os candidatos elegíveis têm o mesmo peso e a capacidade ainda decide quem passa o filtro inicial. α igual a um dá peso proporcional ao espaço livre. α igual a dois favorece ainda mais os destinos com maior espaço. O código compara os valores em escala logarítmica para evitar overflow.»

**O que pode correr em paralelo?**

«O Discord pode mandar novos registos enquanto o temporizador sela e os WebSockets recebem heartbeats e ACKs. O `Arquivo` sincroniza registo e selagem. O `ReplicaRegistry` faz a escolha e a reserva sob o mesmo lock. O coordenador sincroniza os ACKs e a expiração das rondas. O catálogo sincroniza as suas alterações e publica cada versão atomicamente no disco.» Se precisares de explicar a diferença, o **lock** controla o acesso simultâneo em memória e o **ATOMIC_MOVE** controla como o ficheiro definitivo aparece no disco.

### Escrita, confirmação e limites

**Porquê escrever em temporários e enviar o ACK só no fim?**

«Se o nome final aparecesse antes da escrita acabar, poderia ficar um ficheiro incompleto após uma interrupção. Escrevemos no temporário, sincronizamos e publicamos o nome final por mudança atómica, uma vez por ficheiro. O ACK sai depois das duas publicações. O líder também grava atomicamente a versão nova de `catalogo.txt` antes de atualizar o catálogo em memória.»

**Porquê dois critérios de durabilidade?**

«W_MIN dá um mínimo absoluto. A maioria sobe com R. Com R igual a cinco, o mínimo de dois por si só deixaria confirmar com duas cópias e a maioria pede três. Um único ACK deixa apenas uma cópia numa réplica. Esperar pelas R confirmações faz a durabilidade depender também da réplica mais lenta. Neste sistema há um líder e os chunks são imutáveis, portanto o limiar mede quantas réplicas confirmaram os mesmos bytes.»

**E se uma réplica desaparecer após ter enviado ACK?**

«O catálogo guarda que aquela escrita foi confirmada. O heartbeat descreve se a réplica está disponível agora. Um heartbeat por si só diz que o processo comunica, enquanto o inventário relata o que a réplica encontrou no disco. A verificação de posse e a reparação de cópias estão previstas para sprints seguintes.»

## Onde apontar no código

| Se te pedirem para mostrar… | Abre e procura… |
| --- | --- |
| Onde se confirma o LSN e como nasce o chunk | `registar`, `selar` e a chamada a `chunkPublicado` em [Arquivo.java](tpf-lider/src/main/java/tpf/Arquivo.java) |
| Onde entra a autenticação | `ola` e `verificarProva` em [PubSubHub.java](tpf-lider/src/main/java/tpf/PubSubHub.java) |
| Onde se escolhe e reserva | `reserveAndChoose` em [ReplicaRegistry.java](tpf-lider/src/main/java/tpf/ReplicaRegistry.java) e `choose` em [Placement.java](tpf-lider/src/main/java/tpf/Placement.java) |
| Onde a réplica escreve e envia o ACK | `guardar` em [ReplicaStorage.java](tpf-replica/src/main/java/tpf/ReplicaStorage.java) e [ReplicaService.java](tpf-replica/src/main/java/tpf/ReplicaService.java) |
| Onde se valida um ACK ou arranca nova ronda | `ack` e `expirar` em [ReplicationCoordinator.java](tpf-lider/src/main/java/tpf/ReplicationCoordinator.java) |
| Onde se calcula o limiar e publica o novo catálogo | `ackMinimo` em [Wire.java](tpf-wire/src/main/java/tpf/Wire.java) e `confirmar` em [Catalog.java](tpf-lider/src/main/java/tpf/Catalog.java) |

## Demonstração com o Discord

Faz esta parte depois da simulação, com o líder e três réplicas preparados. O README tem o arranque completo. [Consultar o README técnico](README.md#compilar-e-executar)

| Momento | Ação | O que podes dizer |
| --- | --- | --- |
| Antes de escrever | Executa `/estado` e mostra as três réplicas `VIVA`. | «O líder já recebeu heartbeats destas três réplicas e conhece as respetivas quotas.» |
| Registo real | Executa `/registar texto:Teste de defesa` e mostra o LSN da resposta. | «Esta resposta confirma a escrita no log do líder. O número permite-me localizar o registo no chunk que o incluir.» |
| Escrita replicada | Executa `/rajada n:50 intervaloms:0`. Depois da selagem, consulta `/estado` e lê as últimas linhas de `catalogo.txt`. | «O catálogo diz que réplicas confirmaram cada chunk. Posso verificar o intervalo pelos LSN e confirmar as três cópias pelos três IDs.» |
| Verificação no disco | Compara o nome de um `.bin` de uma réplica com a saída de `Get-FileHash -Algorithm SHA256 <ficheiro.bin>`. | «O nome é o hash calculado pelo líder. A saída é o hash recalculado a partir do que a réplica tem guardado.» |
| Perda de ligação | Para uma réplica com Ctrl+C, consulta `/estado` depois de cerca de 6 e 10 segundos desde o último heartbeat e depois relança-a na mesma pasta, sem token. | «O estado passou de viva para suspeita e depois para morta. A mesma réplica voltou a autenticar-se com a chave persistida. Com o heartbeat voltou a viva.» |

Podes abrir `eventos-lider.txt` para apontar para `STORE`, `ACK`, `DURAVEL` e `ESTADO`. O cenário da quarta réplica está demonstrado em 3D e em integração WebSocket no teste `rejeitaHashEIdentidadeErradosERecolocaTerceiraCopia`. Os testes de comandos Discord usam eventos simulados. [Ver testes de integração](tpf-lider/src/test/java/tpf/ReplicaIntegrationTest.java)

## Roadmap do que foi feito

| Etapa | Implementação | Como demonstrar |
| --- | --- | --- |
| 1. Base | Reaproveitar o log, a selagem e a cifra do E2-02. Centralizar parâmetros e formatos partilhados em `tpf-wire`. | O LSN continua após reiniciar. O chunk conserva o mesmo formato. |
| 2. Sessões | Criar `PubSubHub` com token de uso único, Ed25519, tópicos privados e revogação. | Um token gasto ou uma prova antiga são recusados. |
| 3. Réplica | Criar `ReplicaService` e `ReplicaStorage` com chave persistida, inventário, heartbeat, backoff e escrita atómica. | Ver `LIGADO`, `INVENTARIO`, `QUOTA` e os pares `.hdr` e `.bin`. |
| 4. Colocação | Calcular capacidade efetiva e aplicar rendezvous hashing dentro da reserva de `ReplicaRegistry`. | Mostrar o exemplo dos 100 bytes e os resultados de distribuição. |
| 5. Confirmações | Integrar as rondas de `ReplicationCoordinator` com o catálogo e o limiar de durabilidade. | Mostrar o segundo ACK, um ACK rejeitado e o terceiro ACK vindo de uma nova ronda. |
| 6. Operação | Ligar `/estado`, `/replica-token` e `/replica-remover` ao bot. | Gerar tokens como admin e observar `VIVA → SUSPEITA → MORTA → VIVA`. |
| 7. Validação | Correr testes de regressão, concorrência e integração WebSocket. Preparar o guião e a simulação. | Executar `mvnw verify` e ver a saída dos testes e das medições. |

## Três frases para retomar o fio

1. «O LSN confirma um registo no disco do líder. A replicação começa quando o chunk é selado.»
2. «O líder escolhe e reserva espaço. Cada réplica valida o hash, grava a cópia cifrada e só então confirma.»
3. «Com R igual a três, o segundo ACK torna o chunk durável e o terceiro completa o alvo de cópias.»
