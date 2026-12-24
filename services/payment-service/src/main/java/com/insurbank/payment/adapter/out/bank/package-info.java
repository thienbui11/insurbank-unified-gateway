/**
 * MockCoreBankAdapter (profile local/test, schema mock_core_bank), bọc trong MeteredCoreBank để đo mọi lời gọi. Adapter ngân hàng thật: timeout + circuit breaker, không retry lệnh trừ tiền.
 */
package com.insurbank.payment.adapter.out.bank;
