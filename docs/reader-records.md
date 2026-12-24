# Dados pessoais do leitor

## Exportar

`GET /api/readers/{registrationNumber}/export` devolve um JSON com
`registration`, `contact`, `loans`, `requests`, `reservations` e `penalties` do
leitor. O próprio leitor exporta os dados dele; a equipe
(ADMIN e LIBRARIAN) exporta os de qualquer leitor. Senha, tokens e dados de outras
pessoas nunca entram.

## Anonimizar

`POST /api/readers/{registrationNumber}/anonymize`, só para ADMIN, com a matrícula
repetida no corpo:

```json
{ "registrationNumber": "12345" }
```

Responde `204`. Não pode ser desfeito.

| Dado | O que acontece |
|------|----------------|
| Nome | vira `Leitor anonimizado` |
| CPF, e-mail, telefone, endereço, nascimento | apagados |
| Foto | o arquivo sai do storage e o endereço é apagado |
| Conta | removida; as sessões e o link de redefinição de senha deixam de valer |
| Solicitações e reservas abertas | canceladas; um exemplar já separado passa ao próximo da fila |
| Interesses em livros | apagados |
| E-mails do leitor na fila de envio | apagados, inclusive os já enviados |
| `access_log` e `audit_log` | a linha fica, com a matrícula no lugar do e-mail, CPF, telefone ou nome |
| Empréstimos terminados, penalidades, matrícula, curso, turno, módulo e categoria | ficam, para as estatísticas |

### O que muda nas trilhas

O valor só é trocado nas linhas que podem ser deste leitor:

- o ator de um login recusado, onde fica o texto digitado, e o das sessões do próprio
  leitor, quando é o e-mail dele. O ator de uma linha da equipe nunca muda;
- o alvo de uma ação sobre uma pessoa (cadastro, conta, empréstimo, solicitação,
  reserva ou acesso negado). O código de um exemplar igual a um telefone, por exemplo,
  fica.

Um valor que outra conta ou outro leitor também tem, como e-mail, matrícula, CPF ou
telefone, fica nas trilhas, porque a linha pode ser dessa pessoa. A comparação ignora
maiúsculas, espaços nas pontas e, em CPF e telefone, a pontuação. É o caso do telefone
que dois irmãos informam. O log do servidor diz quantos valores ficaram, sem mostrá-los.

### Recusas e repetição

É recusado (`400`) enquanto houver empréstimo em aberto ou se a matrícula do corpo
for outra. Repetir o pedido não muda os dados; cada pedido gera uma linha
`READER_ANONYMIZED` na auditoria, só com a matrícula.

Se o storage não responder, os outros dados já terão sido apagados e a resposta
avisa que falta a foto: repita o pedido para concluir. A mesma resposta sai quando o
endereço é do nosso storage, mas não aponta um arquivo da pasta de fotos: ele fica
gravado para que alguém remova o arquivo. Um endereço de fora só é apagado, e um arquivo
que já não existe conta como removido.

Uma foto, uma solicitação ou uma reserva que estava sendo gravada durante a anonimização
é recusada (`400`), e o arquivo recém-enviado sai do storage. Um e-mail do leitor que já
estava saindo termina de sair; os outros da fila seguem, uma vez cada.

O que o pedido não alcança: endereços IP e navegador nas trilhas, que saem pelo prazo
abaixo; valores que o leitor já tinha trocado antes; o nome dele como autor de um
trabalho publicado no mural; e cópias de segurança do banco.

## Excluir um registro com histórico

Leitor, livro ou exemplar com empréstimo, solicitação ou reserva não pode ser
excluído. A API responde `409` com `code` `RECORD_IN_USE`. Outros conflitos com o que
já está gravado, como um valor único repetido, respondem `409` com `DATA_CONFLICT`.

## Prazo das trilhas

| Variável | Default | Uso |
|----------|---------|-----|
| `LUMILIVRE_LOG_RETENTION_DAYS` | vazio | Dias de guarda de `access_log` e `audit_log` |

Vazio, nada é removido: o prazo é decisão da instituição. Com um número, um job diário
apaga as linhas mais antigas em lotes de mil. O dia do limite fica inteiro, no fuso da
biblioteca: com 30 dias, em 30/06 ficam as linhas a partir de 31/05. Valor menor que 1
impede a subida.

O job roda com os outros jobs diários: na subida e a cada `LUMILIVRE_JOBS_INTERVAL`, no
máximo uma vez por dia, então um servidor que dormiu o executa quando acorda. Depende de
`LUMILIVRE_SCHEDULING_ENABLED`.
