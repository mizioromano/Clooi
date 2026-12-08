# Clooi

App Android che trasforma il robot da scrivania **LOOI** in un robottino più sveglio:

- **Cervello ibrido**: Gemini Nano (gratis, gira sul telefono) per chiacchiere e reazioni; **Claude** per le domande vere e per "guardare" con la fotocamera.
- **Voce**: "Sara robottino calmo" (Kokoro) dal server sul NAS, oppure la voce Google del telefono con lo stesso tono.
- **Corpo**: controllo Bluetooth della base (ruote, testa, sensori) senza l'app ufficiale.

Progetto non ufficiale, senza legami con TangibleFuture. Il protocollo Bluetooth viene dai progetti della community:
andrey-tut/LOOI-Robot, Dan1el0sky/Looi-Robot, lazybodybuilder/Looi, SOOPERCHARGE e looi-livre.

## Installare l'app

1. Apri **Releases → "Clooi - ultima versione"** dal telefono e scarica `Clooi.apk`.
2. Installala (consenti l'installazione da origini sconosciute se richiesto).
3. **Chiudi l'app ufficiale LOOI** (il robot accetta un solo collegamento alla volta).
4. Apri Clooi, concedi Bluetooth, microfono e fotocamera, aggancia il telefono al robot.

Gli aggiornamenti si installano sopra la versione precedente (la firma è sempre la stessa).

## Come si usa

| Gesto | Cosa fa |
|---|---|
| Tocca la faccia | Parli con lui |
| Tocca la testa del robot (sensore frontale) | Parli con lui |
| Tieni premuta la faccia | Ferma tutto |
| Accarezza i lati | Reagisce |
| Sollevalo | Protesta 😄 |

Prova a dire: "balla", "guardati intorno", "esplora la scrivania", "cosa vedi?", "fermati", "dimentica la conversazione".

## Impostazioni (icona ingranaggio)

- **Cervello**: solo gratis / ibrido / sempre Claude.
- **Chiave API di Claude**: da console.anthropic.com. Modello predefinito `claude-haiku-5-5`.
- **Voce**: indirizzo del server sul NAS, Sara o Nicola, tono e velocità (predefiniti 1.18 / 0.90).

## Server voce sul NAS (QNAP)

L'immagine Docker viene compilata da GitHub in `ghcr.io/mizioromano/clooi-voce:latest`.

1. Su GitHub: profilo → **Packages → clooi-voce → Package settings → Change visibility → Public**
   (così il NAS la scarica senza password; contiene solo il motore voce, nessun dato personale).
2. In **Container Station → Applicazioni → Crea**, incolla `server/docker-compose.yml`.
3. Nell'app metti `http://IP-DEL-NAS:8880` e premi "Prova il server del NAS".

In alternativa puoi copiare la cartella `server/` sul NAS e compilarla lì (`docker compose build`).

## Fasi

1. ✅ Faccia, voce, ascolto, cervello ibrido, gesti, reazioni ai sensori.
2. ⏳ Esplorazione migliore a terra (oggi: va dritto e gira quando trova un bordo o un ostacolo).
3. ⏳ Mappa della casa con ARCore e comandi tipo "vai in salotto".
