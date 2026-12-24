# neuro-vpn

**Версия 1.1.11** · Android 10 и выше · Kotlin · Jetpack Compose · WireGuard

VPN-клиент для Android с собственным сервером. Можно направить через VPN весь трафик телефона или выбрать отдельные приложения. На главном экране видны состояние туннеля, время сеанса, скорость приёма и отдачи, а также задержка.

[Галерея](#gallery) · [Маршрутизация](#routing) · [Контроль связи](#connection) · [Приватность](#privacy) · [История версий](#versions)

### Что изменилось в 1.1.11

В режиме «Все приложения» после тайм-аута клиент даёт уже подключённому туннелю до полусекунды на контрольный ответ. Если связь подтверждается, сеанс продолжается без перезапуска WireGuard и уведомления об обрыве.

Во всех трёх режимах основная проверка идёт по UDP. Если ответ задержался, клиент параллельно проверяет сервер по HTTPS через ту же сеть VPN. При смене сети старые ответы теряют силу.

В двух режимах с выбором приложений дополнительного ожидания после тайм-аута нет. Клиент сначала перекрывает прямой доступ для всех приложений, затем сообщает об обрыве. После восстановления связи возвращаются выбранные правила.

<a id="gallery"></a>
## 20 тем главного экрана

В каждой теме свои цвета, расположение показателей и форма переключателя. По умолчанию выбрана **03 · Лёд**. Тему можно сменить во время сеанса, сохранив подключение и правила маршрутизации.

<table>
  <tr>
    <td align="center" width="25%"><a href="docs/themes/01.webp"><img src="docs/themes/01.webp" width="205" alt="Главный экран в теме «Синяя волна»"></a><br><sub>01</sub> <strong>Синяя волна</strong></td>
    <td align="center" width="25%"><a href="docs/themes/02.webp"><img src="docs/themes/02.webp" width="205" alt="Главный экран в теме «Плазма»"></a><br><sub>02</sub> <strong>Плазма</strong></td>
    <td align="center" width="25%"><a href="docs/themes/03.webp"><img src="docs/themes/03.webp" width="205" alt="Главный экран в теме «Лёд»"></a><br><sub>03</sub> <strong>Лёд</strong></td>
    <td align="center" width="25%"><a href="docs/themes/04.webp"><img src="docs/themes/04.webp" width="205" alt="Главный экран в теме «Горизонт»"></a><br><sub>04</sub> <strong>Горизонт</strong></td>
  </tr>
  <tr>
    <td align="center" width="25%"><a href="docs/themes/05.webp"><img src="docs/themes/05.webp" width="205" alt="Главный экран в теме «Сияние»"></a><br><sub>05</sub> <strong>Сияние</strong></td>
    <td align="center" width="25%"><a href="docs/themes/06.webp"><img src="docs/themes/06.webp" width="205" alt="Главный экран в теме «Импульс»"></a><br><sub>06</sub> <strong>Импульс</strong></td>
    <td align="center" width="25%"><a href="docs/themes/07.webp"><img src="docs/themes/07.webp" width="205" alt="Главный экран в теме «Титан»"></a><br><sub>07</sub> <strong>Титан</strong></td>
    <td align="center" width="25%"><a href="docs/themes/08.webp"><img src="docs/themes/08.webp" width="205" alt="Главный экран в теме «Гонка»"></a><br><sub>08</sub> <strong>Гонка</strong></td>
  </tr>
  <tr>
    <td align="center" width="25%"><a href="docs/themes/09.webp"><img src="docs/themes/09.webp" width="205" alt="Главный экран в теме «Спектр»"></a><br><sub>09</sub> <strong>Спектр</strong></td>
    <td align="center" width="25%"><a href="docs/themes/10.webp"><img src="docs/themes/10.webp" width="205" alt="Главный экран в теме «Реактор»"></a><br><sub>10</sub> <strong>Реактор</strong></td>
    <td align="center" width="25%"><a href="docs/themes/11.webp"><img src="docs/themes/11.webp" width="205" alt="Главный экран в теме «Фудзи»"></a><br><sub>11</sub> <strong>Фудзи</strong></td>
    <td align="center" width="25%"><a href="docs/themes/12.webp"><img src="docs/themes/12.webp" width="205" alt="Главный экран в теме «Ежевика»"></a><br><sub>12</sub> <strong>Ежевика</strong></td>
  </tr>
  <tr>
    <td align="center" width="25%"><a href="docs/themes/13.webp"><img src="docs/themes/13.webp" width="205" alt="Главный экран в теме «Автоспорт»"></a><br><sub>13</sub> <strong>Автоспорт</strong></td>
    <td align="center" width="25%"><a href="docs/themes/14.webp"><img src="docs/themes/14.webp" width="205" alt="Главный экран в теме «Графит»"></a><br><sub>14</sub> <strong>Графит</strong></td>
    <td align="center" width="25%"><a href="docs/themes/15.webp"><img src="docs/themes/15.webp" width="205" alt="Главный экран в теме «Напряжение»"></a><br><sub>15</sub> <strong>Напряжение</strong></td>
    <td align="center" width="25%"><a href="docs/themes/16.webp"><img src="docs/themes/16.webp" width="205" alt="Главный экран в теме «Затмение»"></a><br><sub>16</sub> <strong>Затмение</strong></td>
  </tr>
  <tr>
    <td align="center" width="25%"><a href="docs/themes/17.webp"><img src="docs/themes/17.webp" width="205" alt="Главный экран в теме «Ледник»"></a><br><sub>17</sub> <strong>Ледник</strong></td>
    <td align="center" width="25%"><a href="docs/themes/18.webp"><img src="docs/themes/18.webp" width="205" alt="Главный экран в теме «Океан»"></a><br><sub>18</sub> <strong>Океан</strong></td>
    <td align="center" width="25%"><a href="docs/themes/19.webp"><img src="docs/themes/19.webp" width="205" alt="Главный экран в теме «Дюны»"></a><br><sub>19</sub> <strong>Дюны</strong></td>
    <td align="center" width="25%"><a href="docs/themes/20.webp"><img src="docs/themes/20.webp" width="205" alt="Главный экран в теме «Орбита»"></a><br><sub>20</sub> <strong>Орбита</strong></td>
  </tr>
</table>

Экраны отрисованы кодом приложения с одинаковыми демонстрационными показателями, без системных панелей и кнопки настроек. Нажатие на изображение открывает его в полном размере.

<details>
<summary>Первые макеты главного экрана и настроек · 1.0.0</summary>

<p align="center">
  <img src="docs/ice.webp" width="36%" alt="Первый макет главного экрана в теме «Лёд»">
  &nbsp;&nbsp;
  <img src="docs/settings.webp" width="36%" alt="Первый макет настроек в теме «Лёд»">
</p>

</details>

<a id="routing"></a>
## Маршрутизация приложений

| Режим | Через VPN | Напрямую |
| --- | --- | --- |
| Все приложения | Все приложения | — |
| Только выбранные | Приложения из списка | Остальные приложения |
| Все, кроме выбранных | Приложения вне списка | Приложения из списка |

Правила меняются при выключенном VPN. Пока устанавливается или завершается соединение, переключатель на экране приглушён и не принимает повторных нажатий. Управлять VPN также можно из шторки Android и с виджета. В настройках доступно автоматическое подключение после перезагрузки.

<a id="connection"></a>
## Контроль связи и скорости

**При обрыве.** Обнаружив потерю связи, клиент берёт под контроль все маршруты, блокирует трафик и показывает уведомление. После восстановления туннеля он возвращает выбранные правила. Ручное отключение VPN возвращает прямой доступ в интернет.

Блокировка действует в пределах работающего VPN-сервиса. До обнаружения обрыва приложения, исключённые из туннеля, могут продолжать обмен данными напрямую.

**Во время сеанса.** Текущая скорость рассчитывается по счётчикам WireGuard и видна в уведомлении, даже когда приложение свёрнуто. Нажатие на показатель открывает объём трафика, внешний IP и время последнего замера.

**При подключении.** Клиент измеряет скорость загрузки и отдачи от телефона через VPN до внешнего узла LibreSpeed (Clouvider). Внешний IP определяется через Cloudflare. На экране остаётся последний успешный замер. Прерванный тест его не заменяет.

<a id="privacy"></a>
## Устройства, приватность и обновления

- **Активация.** У каждого устройства свой одноразовый код и своя пара ключей WireGuard. Доступ отдельного устройства можно отозвать без отключения остальных.
- **Хранение.** Клиент шифрует конфигурацию устройства с помощью ключа из Android Keystore.
- **Диагностика.** Технический журнал хранит события до 30 дней. В записи входят время, версия, режим маршрутизации, тема и коды состояния. В них нет содержимого запросов, IP-адресов или названий приложений.
- **Обновления.** При запуске клиент проверяет версию на сервере. При нажатии «Обновить» клиент отключает активный VPN до проверки и загрузки APK. Прерванную загрузку можно продолжить. Перед установкой клиент проверяет подпись пакета. До следующего включения VPN трафик идёт напрямую.

<a id="versions"></a>
## История версий

| Версия | Изменения |
| --- | --- |
| [1.1.11](https://github.com/Kentokpro/neuro-vpn/commit/9c6b6e85429b6e8dcaf9c1585b663a73a25734c8) | Перепроверка связи с сохранением полного туннеля, резервная проверка через VPN и ожидание появления сети Android при запуске. |
| [1.1.10](https://github.com/Kentokpro/neuro-vpn/commit/9bd288ac5116cd58d3d468b788c7b522d66d0fc5) | Проверка связи внутри WireGuard без открытия нового HTTPS-соединения. Повтор при потере пакета и проверка метки ответа. Возврат из списка приложений на главный экран. |
| [1.1.9](https://github.com/Kentokpro/neuro-vpn/commit/00175cc8e8d96aace7c78ef5ab926132ee2af47f) | Параллельная проверка при задержке ответа, диагностика доступности сети и активности замера скорости. |
| [1.1.8](https://github.com/Kentokpro/neuro-vpn/commit/ac5900befb90f9cc478085702f207407dfd8b21b) | Параметры портов WireGuard и API вынесены в окружение сборки и сервера. Добавлена поддержка перехода между конфигурациями. |
| [1.1.7](https://github.com/Kentokpro/neuro-vpn/commit/daca10e926c8737fd0dcd72bbe474f4d5721b54b) | Последовательная обработка команд подключения, восстановление правил для приложений и журнал технических событий. |
| [1.1.6](https://github.com/Kentokpro/neuro-vpn/commit/4cf1ab0546813f02d559881fe9da39af60bd2207) | В девяти темах переключатель перенесён ниже для управления одной рукой. |
| [1.1.5](https://github.com/Kentokpro/neuro-vpn/commit/e654e52801f9cb96c629b2b2c7286ec08f7ee0b9) | Компактное отображение последнего успешного замера скорости во всех темах. |
| [1.1.4](https://github.com/Kentokpro/neuro-vpn/commit/2a5c26f9b097fbcbac12b61e9887ec76a86dc081) | Тестовый выпуск для проверки обновления с 1.1.3. |
| [1.1.3](https://github.com/Kentokpro/neuro-vpn/commit/1c8a28c0613f289ca766f3c9d52c57cdf80e263b) | Единая кнопка обновления, продолжение загрузки APK и отображение результата установки. |
| [1.1.2](https://github.com/Kentokpro/neuro-vpn/commit/cd2737a47da3920543ce41ee38086898e7710770) | Тестовый выпуск для проверки обновления при включённом VPN. |
| [1.1.1](https://github.com/Kentokpro/neuro-vpn/commit/7b107ce08dc918ad5f03c31d6c9e04c4cfd3ed51) | Отключение VPN перед загрузкой обновления и продолжение установки после выдачи разрешения Android. |
| [1.1.0](https://github.com/Kentokpro/neuro-vpn/commit/df865f5ffd8180db3f5f1fbb1aafde1a233848b2) | Индивидуальные макеты и переключатели, проверка контраста текста и отрисовки тем на Android 15. |
| [1.0.0](https://github.com/Kentokpro/neuro-vpn/commit/cc0f26997a3e800e9cdb5b5bdf1539bc3f7ca088) | Первый выпуск клиента и сервера с WireGuard, активацией устройств и подписанными обновлениями. |
