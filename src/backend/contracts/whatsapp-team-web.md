# Área da equipe em homologação

A área usa HTTPS na mesma origem da API de homologação. A ativação exige o
perfil Spring `homolog`, `WA_MVP_ONLINE=true`, um coorte real existente e
uma instância Evolution dedicada. O painel começa desligado. Consultas e mutações
de participantes retornam 503 até a política de ingresso estrito da API estar
ativa. Disponibilize a área após a troca e a verificação do receptor.

## Sessão

- `GET /equipe/login` inicia a autorização do GitHub App com estado de uso
  único e PKCE S256. `GET /equipe/callback` valida a tentativa e volta para
  `/equipe`. Falhas retornam à página com `auth=invalid|denied|unavailable`.
- `GET /equipe/api/session` retorna `{login, csrfToken}`. A sessão dura até
  30 minutos e expira também após reiniciar a API.
- `POST /equipe/api/logout` recebe `{}` e retorna 204.
- O GitHub App tem instalação dedicada a `mathwidu/Vanrides-Projeto-Inovacao`,
  com acesso de leitura a Metadata e tokens expiráveis. A API consulta a
  permissão atual de escrita, manutenção ou administração do próprio usuário
  na instalação em cada operação autenticada. Tokens GitHub ficam na API.
- Os POSTs do navegador exigem `Content-Type: application/json`, `Origin`
  igual à origem HTTPS do painel e `X-CSRF-Token` da sessão. As rotas usam
  cookies opacos `HttpOnly`, `Secure` e `SameSite=Lax`.

## Participantes

`POST /equipe/api/participants/status` recebe `{phoneNumber}` em formato
internacional E.164. A consulta de existência na Evolution define o PN
canônico. O status só lê o coorte configurado.

`POST /equipe/api/participants` recebe `{phoneNumber, action, operationId}`.
A equipe escolhe uma das ações e informa um UUID v4 da operação:

- `ADMIT_PASSENGER` libera a conversa para cadastro do passageiro. A pessoa
  preenche o próprio perfil e aceite no WhatsApp.
- `ISSUE_DRIVER_INVITE` emite ou recupera o convite ativo para um perfil
  elegível. O motorista envia somente o código no WhatsApp. A validade máxima
  é de 24 horas e o perfil ativo impede nova emissão.
- `RENEW_DRIVER_INVITE` revoga o convite anterior já expirado e emite outro
  com novo UUID. Uma nova ação de emissão sobre convite expirado pede renovação.

Repetir o mesmo `operationId` com a mesma conta GitHub e os mesmos dados
recupera o resultado da operação. O código de um convite válido é reconstruído
no servidor. O recibo no banco guarda ator GitHub, ação, IDs, data, correlação e
HMAC do pedido. O histórico de perfil e consentimento permanece com o produto.

As respostas indicam `admissionStatus` (`ADMITTED` ou `NOT_ADMITTED`) e
`inviteStatus` (`NONE`, `ACTIVE`, `EXPIRED`, `REVOKED` ou `CONSUMED`).
Conforme o caso incluem `identityId`, `profileRole`, `profileStatus`,
`inviteId`, `expiresAt`, `operationId` e `driverInviteCode`. O código só
é exibido na resposta de mutação ou recuperação elegível. Erros usam `code`
e `correlationId`; conflitos específicos incluem `ADMISSION_CONFLICT`,
`PROFILE_CONFLICT`, `INVITE_EXPIRED`, `INVITE_NOT_RENEWABLE` e
`INVITE_UNAVAILABLE`.

Se a Evolution retornar um PN diferente do número digitado, a API preserva a
identidade canônica existente. Uma admissão histórica com o número digitado
pode coexistir se pertencer ao mesmo coorte, tiver apenas seu alias PN e estiver
livre de vínculos de domínio. Um conflito com dados existentes exige revisão.

## Motorista de teste da equipe

Serve para testar o cadastro do passageiro sem um segundo número de motorista.
Há no máximo um motorista de teste por coorte, criado na primeira emissão de
convite. Ele é um perfil `DRIVER` ativo sem telefone, sem conversa e sem
aparelho, com uma rotina de ida ativa todos os dias às 07:30 e destino
fictício. A tabela `wa.team_test_driver` identifica esse motorista.

`POST /equipe/api/test-driver/status` recebe `{}` e retorna `driverReady`,
`driverName` e `links`. Cada item de `links` traz `linkId`, `passengerName`,
`state` (`REQUESTED` ou `APPROVED`), `requestedAt`, `pointPending` e
`routines`. A implementação local com V45 acrescenta `pickupOptions`: cada
opção contém `pickupId` opaco e os nomes dos trajetos que usam aquela proposta.
Telefone, pin e coordenadas não são retornados. A interface mostra nomes de
trajetos; os identificadores ficam apenas no transporte técnico.

`POST /equipe/api/test-driver` recebe `{action, operationId}` e, nas decisões,
`linkId`. Decisões sobre ponto aceitam também `pickupId` para selecionar a
proposta exata. Sem esse campo, o corpo legado continua aceito: o domínio só
escolhe automaticamente se houver uma única proposta referenciada naquele
vínculo. Havendo mais de uma, retorna `POINT_SELECTION_REQUIRED` (409), sem
mutação. Campo presente nulo, inválido ou inesperado continua sendo erro.
Recusar/encerrar vínculo não recebem `pickupId`.

Ações:

- `ISSUE_TEST_PASSENGER_INVITE` emite um convite de passageiro desse motorista,
  com um uso e validade de 24 horas. A resposta traz `passengerInviteCode`,
  `expiresAt` e `inviteStatus`. O passageiro envia `PASSAGEIRO <código>`.
- `APPROVE_TEST_LINK` mantém compatibilidade com pedidos legados `REQUESTED`.
  Convites novos já autorizam a pessoa; a conferência restante é a do ponto.
  As mesmas validações da aprovação pelo WhatsApp se aplicam.
- `REJECT_TEST_LINK` recusa um pedido `REQUESTED` desse motorista.
- `RECTIFY_TEST_POINT` pede ao passageiro que corrija somente o ponto selecionado.
  Outros trajetos e o embarque anteriormente aprovado permanecem intactos.
- `APPROVE_TEST_POINT` aprova o novo ponto de um vínculo `APPROVED`.
- `CLOSE_TEST_LINK` encerra um vínculo `APPROVED`.

As decisões retornam `linkId` e `linkState`. Pedido de outro motorista ou fora
do estado admitido pela ação retorna `LINK_UNAVAILABLE` sem alterar dados. Repetir o mesmo
`operationId` segue a regra das operações de participantes; o código do
convite é reconstruído no servidor enquanto o convite puder ser usado.
O recibo guarda o motorista de teste em `identity_id` e o convite ou o vínculo.

Diferenças em relação a um motorista real:

- A conferência de mesma instância Evolution não se aplica a ele. A de coorte
  continua valendo.
- Mensagens do passageiro que iriam para ele (pedido, troca de ponto,
  encerramento) não são criadas. A área mostra esses pedidos na lista.
- Cada decisão da área envia ao passageiro o mesmo aviso que um motorista real
  geraria. Esses avisos usam a política de entrega `team-test-driver-v1`
  (`purpose` `OPERATIONAL`), registrada em `wa.team_passenger_notice`. A
  entrega é cancelada se o vínculo ou o ponto mudarem antes do envio.
- Presença, saída, GPS e avisos de aproximação não acontecem para os
  passageiros dele, porque essas rotinas exigem a conversa do motorista.

## Demo do mapa

`POST /equipe/api/demo/notices` faz o bot enviar por WhatsApp real, a um
participante já liberado (normalmente o telefone de um integrante da equipe), o
mesmo texto do aviso de aproximação. A página usa a rota quando a van simulada
chega a 800 m de uma parada. Valem as regras dos demais POSTs: sessão GitHub,
`X-CSRF-Token`, `Origin` do painel, JSON de até 2048 bytes e rota exata.

O corpo aceita somente `{operationId, phoneNumber}`: um UUID v4 e o telefone
E.164. Resposta 200:

- `{"status":"QUEUED","expiresAt":"<ISO-8601>"}` na primeira vez.
- `{"status":"ALREADY_QUEUED","expiresAt":"<ISO-8601>"}` ao repetir o mesmo
  `operationId` com a mesma conta e o mesmo telefone. Nada novo é criado.
- Reusar o `operationId` com outro telefone, outra conta ou outra ação retorna
  `IDEMPOTENCY_CONFLICT` (409).

O participante precisa ter perfil `ACTIVE` e os avisos de chegada ligados
(`preferences_json.APPROACH_MESSAGES` verdadeiro, o mesmo critério do aviso de
aproximação real; o participante liga com "ligar avisos chegada"). Cada
participante aceita um aviso por 60 segundos: um pedido novo dentro dessa
janela, mesmo com outro `operationId`, é recusado com `RATE_LIMITED`.

O aviso é gravado em `wa.message_outbox` (`purpose` `OPERATIONAL`, política de
entrega `team-demo-v1`, `business_key` `team-demo:<operationId>`) e em
`wa.team_demo_notice`, com validade de 120 segundos. O recibo da operação fica
em `wa.team_admission_operation` com a ação `DEMO_NOTICE`; essas linhas contam
para `teamAdmitted`, que já exige admissão prévia. O destinatário e a origem do
envio são a última mensagem que o participante mandou ao bot. A entrega é
cancelada se a conversa for pausada, se o perfil deixar de ser `ACTIVE`, se os
avisos de chegada forem desligados ou se a identidade deixar de ter um único
alias de envio antes do envio.

Erros usam `code` e `correlationId`:

- `WHATSAPP_NOT_FOUND` (404): o número não existe no WhatsApp.
- `RESOURCE_NOT_ACCESSIBLE` (404): nenhum participante com esse telefone.
- `ACTION_NOT_ALLOWED` (403): o participante existe, mas não foi liberado pela
  equipe ou o perfil não está `ACTIVE`.
- `CONVERSATION_PAUSED` (409): a conversa está pausada para atendimento.
- `PARTICIPANT_NOT_CONTACTED` (409): o participante nunca escreveu ao bot,
  então não há mensagem de origem para responder.
- `APPROACH_MESSAGES_OFF` (409): o participante desligou os avisos de chegada.
- `RATE_LIMITED` (429): já houve um aviso de demonstração para esse participante
  nos últimos 60 segundos.
- `ADMISSION_CONFLICT` (409): aliases do telefone em conflito com dados existentes.
- `INVALID_PAYLOAD` (400), `INVALID_CREDENTIAL` (401) e `DEPENDENCY_UNAVAILABLE`
  (503) seguem as regras dos demais POSTs.

## Ingresso Evolution

O receptor em modo API envia o mesmo envelope técnico de `/events` por
`POST /integrations/whatsapp/v1/team-events`, com a credencial `CHANNEL` e
o header obrigatório `X-Vanrides-Admission-Policy: TEAM_V1`. A API aplica a
política estrita na instância configurada e confirma o mesmo header no 202.
Versões sem essa rota recusam o pedido. `/events` também aplica a política
estrita à instância quando a flag estiver ativa.

A política requer PN associado ao coorte real e uma liberação registrada no
painel, ou um perfil/convite bootstrap já existente. Uma admissão antiga que
tenha somente alias PN precisa ser reafirmada no painel. Antes de ativar a
política, confira se os legados elegíveis coincidem com os contatos já liberados.

Para vincular um LID novo, a Evolution deve verificá-lo na consulta autenticada
ou enviá-lo em evento da mesma instância com um PN já admitido e compatível.
A primeira mensagem válida pode vincular esse LID se ele estiver livre e a
identidade ainda não tiver outro. Mensagem duplicada não cria vínculo. PN
desconhecido, LID isolado desconhecido e aliases conflitantes retornam
`IGNORED` sem criar identidade ou entrada na inbox.

## Configuração privada

As chaves abaixo usam o prefixo `VANRIDES_WA_TEAM_WEB_`:

- `ENABLED` e `STRICT_INGRESS` começam em `false`. Para abrir as operações
  de participantes, ative ambas após conferir as admissões e preparar o receptor.
- `COHORT_ID` e `INSTANCE` identificam o coorte real e a instância em uso.
- `GITHUB_CLIENT_ID` e `GITHUB_INSTALLATION_ID` identificam o GitHub App e
  sua instalação. Configure a callback para `WA_PUBLIC_BASE_URL/equipe/callback`.
- `GITHUB_CLIENT_SECRET_FILE`, `EVOLUTION_KEY_FILE` e `EVOLUTION_CA_FILE`
  apontam para arquivos privados montados. A origem TLS interna da Evolution
  fica em `EVOLUTION_ORIGIN`.
