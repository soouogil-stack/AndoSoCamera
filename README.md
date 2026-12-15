# Ando Só Câmera

A câmera do peregrino: fotografa o caminho de dia, o céu à noite e conta a jornada no fim.
Siga a jornada: [@a.n.d.o_so](https://instagram.com/a.n.d.o_so)
App de câmera Android feito sob medida para o **Motorola Edge 60 Pro**.

## Etapa 1 (em construção)
- **Auto** – só apontar e tocar (foto e vídeo).
- **Pro** – ISO, obturador, foco, balanço de branco, EV, RAW (DNG), histograma, zebra e focus peaking.
- **Caminhada** – vídeo com estabilização máxima ou modo **Gyroflow** (grava o giroscópio em `.gcsv`).
- **Paisagem** – ultrawide, HDR por bracketing e nível do horizonte.
- **Timelapse** – intervalo ajustável, exposição travada.
- **Astro** – céu empilhado com alinhamento das estrelas, rastro de estrelas e céu em vídeo; dark frames, remoção de pixels quentes, rejeição de satélites e redução de poluição luminosa.
- **Lua** – teleobjetiva, exposição manual e *lucky imaging*.
- Painel de trilha (bateria, temperatura, espaço), tela vermelha noturna e botões de volume como disparador.

## Etapa 2
- **Diário do Peregrino** – grava a trilha do dia pelo GPS em segundo plano (celular no bolso), com pausa automática; carimbos da credencial (foto ou carimbo digital); exporta GPX.
- **Vídeo do trajeto** – voo 3D sobre o relevo real seguindo a trilha, fotos abrindo onde foram tiradas, números ao vivo, perfil de altitude e resumo do dia; modelos para Reels, feed, TikTok/Shorts, YouTube (até 4K) e WhatsApp; música opcional; mapa offline.
- **Assinatura** – cópia da foto com @a.n.d.o_so, dia, km e cidade; as fotos levam a posição do GPS.
- **Caçador de meteoros** – sensor ligado direto, salva cada meteoro e monta uma imagem com todos.
- Diagnóstico com testes de GPS, mapa e vídeo 3D.

Mapas: relevo [Terrain Tiles](https://registry.opendata.aws/terrain-tiles) (Mapzen/AWS; SRTM e GMTED2010, USGS) ·
satélite Sentinel-2 cloudless (https://s2maps.eu, EOX IT Services GmbH, dados Copernicus Sentinel modificados), uso pessoal.

## Etapas seguintes
- **Etapa 3:** Céu com nomes (inclusive constelações indígenas), planejador e integração com o Ando Só Player.

## Compilar
O GitHub compila sozinho a cada envio (aba **Actions** → artefato `AndoSoCamera-apk`).
Localmente: `./gradlew assembleRelease`.
