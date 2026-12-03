# Defesa do Sprint E2-03

O E2-02 já conseguia confirmar um registo depois de o guardar localmente e selá-lo num chunk cifrado. O E2-03 acrescenta cópias desse chunk em processos independentes. Abre a [demonstração 3D](demonstracao-3d.html) no navegador e usa os botões para percorrer o fluxo. O [README técnico](README.md) contém os comandos, o protocolo e as oito questões da issue.

## Guião para apresentar

1. **Começa pelo LSN.** «Quando o bot devolve o LSN, o registo já foi forçado para disco no líder. Depois da selagem é que começa a replicação.» Mostra as etapas **Registo local** e **Selagem**.
2. **Explica como a réplica entra.** «O token autoriza o primeiro registo. Ed25519 prova que a réplica tem a chave privada correspondente à chave pública que o líder guarda. Nas ligações seguintes basta assinar um novo desafio.» Distingue a chave de identidade Ed25519 da chave mestra usada para a cifra.
3. **Avança até STORE.** «O líder ordena os destinos com rendezvous hashing ponderado pelo espaço livre. Escolhe e reserva no mesmo monitor. A réplica só recebe o cabeçalho e os bytes cifrados.» Explica o exemplo de dois chunks de 60 bytes para 100 livres.
4. **Para no segundo ACK.** «Com R=3 e W_MIN=2, a maioria é 2. Neste momento já temos durabilidade e ainda estamos subreplicados, porque faltam confirmar três cópias.» Avança para o terceiro ACK e mostra a mudança em **Subreplicado**.
5. **Muda para ACK inválido e nova ronda.** «A mensagem declara um hash errado. O líder ignora a confirmação, mantém as duas cópias válidas e, ao expirar o prazo, tenta o quarto destino. O ID autenticado também impede uma réplica de responder por outra.»
6. **Fecha com persistência.** «O catálogo é publicado atomicamente a cada alteração. No reinício, o líder recupera a lista de cópias confirmadas. Os heartbeats acompanham a disponibilidade e o inventário mostra o que cada réplica encontrou no seu disco.»

### Números para justificar

| Caso | ACKs válidos | Estado do catálogo | Cópias face ao alvo |
| --- | ---: | --- | --- |
| R=3, uma réplica | 1 | `SELADO` | 1/3, subreplicado |
| R=3, duas réplicas | 2 | `DURAVEL` | 2/3, subreplicado |
| R=3, três réplicas | 3 | `DURAVEL` | 3/3 |
| R=5 e W_MIN=2 | 3 | `DURAVEL` | 3/5, subreplicado |

Se o professor perguntar se um ACK garante que a réplica tem a cópia para sempre, explica que o ACK regista a confirmação dessa escrita. Os heartbeats dão informação sobre disponibilidade. A verificação de posse e a reparação de cópias estão previstas para sprints seguintes.

## Roadmap do que foi feito

| Etapa | Implementação | Como demonstrar |
| --- | --- | --- |
| 1. Base | Reaproveitar o log, a selagem e a cifra do E2-02. Separar parâmetros e formatos partilhados em `tpf-wire`. | O LSN continua após reiniciar. O chunk conserva o mesmo formato. |
| 2. Sessões | Criar `PubSubHub` com token de uso único, Ed25519, tópicos privados e revogação. | Um token gasto ou uma prova antiga são recusados. |
| 3. Réplica | Criar `ReplicaService` e `ReplicaStorage` com WebSocket, chave persistida, inventário, heartbeat, backoff e escrita atómica. | Ver `LIGADO`, `INVENTARIO`, `QUOTA` e os pares `.hdr` e `.bin`. |
| 4. Colocação | Medir capacidade efetiva e aplicar rendezvous hashing dentro da reserva de `ReplicaRegistry`. | Com α=1, 8 MB ficou em primeiro em 40,16% dos 10 000 chunks. Para 2 MB, foram 9,93%. |
| 5. Confirmações | Integrar as rondas de `ReplicationCoordinator` com o catálogo persistente e o limiar de durabilidade. | Mostrar o segundo ACK, um ACK rejeitado e o terceiro ACK de uma nova ronda. |
| 6. Operação | Ligar `/estado`, `/replica-token` e `/replica-remover` ao bot. | Gerar tokens como admin e observar `VIVA → SUSPEITA → MORTA → VIVA`. |
| 7. Validação | Correr testes de regressão, integração WebSocket e concorrência. Preparar este guião e a simulação. | Executar `mvnw verify` e apresentar a simulação antes da demonstração com o Discord. |

## Demonstração com o bot

1. Antes da apresentação, arranca o líder e três réplicas com os passos do README. Confirma `VIVA` nas três com `/estado`.
2. Corre `/rajada n:50 intervaloms:0`. Espera pela selagem e mostra a entrada `DURAVEL` com três IDs no catálogo. Escolhe um `.bin` e confirma um SHA-256 numa réplica.
3. Para uma réplica com Ctrl+C. A partir do último heartbeat, espera cerca de 6 segundos para ver `SUSPEITA` e cerca de 10 para `MORTA`. Relança-a no mesmo diretório, sem token, e verifica que volta a `VIVA`.
4. Usa o cenário 3D **ACK inválido e nova ronda** para explicar a validação. O teste automatizado `rejeitaHashEIdentidadeErradosERecolocaTerceiraCopia` exercita este caso no hub real, como teste de falhas de protocolo.
