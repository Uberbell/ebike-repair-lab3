# Демонстрация лабораторной №4

Все внешние запросы проходят через API Gateway `http://localhost:3000`. Каталог, расписание, заказы, оплата и уведомления — отдельные HTTP-сервисы с независимыми хранилищами в памяти процесса.

## Успешная запись

1. Посмотрите услуги: `GET /api/v1/services?zoneId=msk-center&page=1&size=20` и окна: `GET /api/v1/slots?zoneId=msk-center&date=2030-04-15&page=1&size=20`.
2. Создайте заказ `POST /api/v1/orders`, передав уникальный `Idempotency-Key` и JSON:

```json
{
  "serviceId": "1b594f0e-44ef-44c9-8762-251f7cbec101",
  "slotId": "1b594f0e-44ef-44c9-8762-251f7cbec102",
  "zoneId": "msk-center",
  "address": "Москва, ул. Примерная, д. 10",
  "phone": "+79990000001"
}
```

Система отвечает `202` и `AWAITING_PAYMENT`. Повтор с тем же ключом и тем же JSON возвращает первый заказ; другое тело с этим ключом возвращает `409 IDEMPOTENCY_CONFLICT`.
3. Получите платёж через `GET /api/v1/orders/{orderId}/payment`. Имитируйте оплату запросом `POST /webhooks/v1/payments`, указав `X-Provider-Timestamp` и тело с `providerEventId`, `merchantReference` (это `paymentId`), `status: CAPTURED`, `amountMinor` и `currency` из платежа.
4. Проверьте `GET /api/v1/orders/{orderId}`: статус `CONFIRMED`. В `GET /api/v1/notifications?orderId={orderId}` появится `order.confirmed`.

## Сбой и компенсация

Создайте второй заказ с новым ключом и `slotId: 1b594f0e-44ef-44c9-8762-251f7cbec112`. Для тестовой имитации сбоя получите удержание через `GET /internal/v1/demo/holds/by-order/{orderId}`, затем вызовите `POST /internal/v1/demo/holds/{holdId}/expire`. После этого отправьте webhook `CAPTURED` с уникальным `providerEventId`. Подтвердить удержание не получится, поэтому сага закажет полный возврат. Проверьте, что заказ и платёж перешли в `REFUNDED`, а уведомления содержат `order.refunded`.

## Реальные взаимодействия и моки

Реальны локальные HTTP API сервисов, маршрутизация Gateway и синхронные REST-вызовы заказов к каталогу, расписанию и оплате. Брокер событий, внешний платёжный провайдер и SMS-провайдер заменены локальными моками. Публикация событий проходит через внутрипроцессный mock broker; он не сохраняет сообщения между перезапусками.
