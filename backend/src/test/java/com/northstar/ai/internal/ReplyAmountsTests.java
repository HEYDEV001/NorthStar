package com.northstar.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The amount check's rules as a table (step 4.4b, workflow-spec.md section 11, How step 4.4b checks and sends a reply):
 * what a reply may not say, and what must still pass.
 */
class ReplyAmountsTests {

    @ParameterizedTest
    @ValueSource(
            strings = {
                // A currency sign or word next to a number.
                "It is ₹500.",
                "It is ₹ 500",
                "₹50,000 noted, thanks!",
                "Rs 500 only",
                "Rs.500",
                "Rs. 500 per hour",
                "Rs.five hundred",
                "₨500",
                "500rs",
                "500/-",
                "INR 99",
                "99 INR",
                "99 (INR)",
                "rupees 99",
                "about 99 rupees",
                "99 Indian rupees",
                "Rupees only 99",
                "five hundred rupees",
                "a hundred rupees",
                "$20",
                "20 dollars",
                "€ 15",
                "15 paise",
                "₹20 December",
                "500 रुपये",
                "५०० रुपये",
                "रु. ५००",
                "paanch sau rupaye",
                "₹ *500*",
                "₹​5​0",
                "₹５００",
                // A number with k, L or Cr.
                "around 50k",
                "50 K",
                "50k-60k",
                "2L",
                "2.5 L",
                "1 Cr",
                "1.5cr",
                // Lakh, crore and the rest, with or without a number.
                "2 lakh",
                "a few lakhs",
                "one lac",
                "1.5 crore",
                "fifty thousand",
                "50 thousand",
                "ten thousands",
                "पचास हज़ार",
                "पचास हज़ार",
                "पचास हजार",
                "दो लाख",
                "एक करोड़",
                "pachas hazaar",
                // Percentages.
                "10% off",
                "10 %",
                "10 percent",
                "ten per cent",
                "10％",
                "दस 10 प्रतिशत",
                // Grouped thousands.
                "50,000",
                "1,50,000",
                "1,00,00,000",
                "1 50 000",
                "50 000",
                "50.000",
                "50'000",
                "50’000",
                "50 000",
                // Bare numbers of 4 to 7 digits.
                "The package is 5000",
                "5000.",
                "45000",
                "4500000",
                "*5000*",
                "5_000",
                "5‍000",
                "५०००",
                "5️⃣0️⃣0️⃣0️⃣",
                "5000-10000",
                "5000 - 10000",
                "60000-70000",
                "60000 70000",
                "62500-67500",
                "8500-125000",
                "1234.50",
                "Your PIN code is 411001.",
                "2000",
                "1800",
                "2026.50",
                "20261",
                // Near something that passes.
                "Call 98765 43210 about the 5000 package",
                "+91 98765 43210 5000",
                "20/12/2026, 5000",
                "On 20.12.2026 for 50.000",
                "Noted for December 2026: 45000"
            })
    void refuses(String reply) {
        assertThat(ReplyAmounts.states(reply)).as(reply).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Hello! What kind of shoot do you have in mind?",
                "Could you share your budget in rupees?",
                "What is your budget (in ₹)?\nAnd how many guests, 100 or 200?",
                "Is that in rupees? 2 days or 3?",
                "1. Your location\n2. Your budget in INR\n3. The date",
                "One question: what is your budget in rupees?",
                // Small numbers.
                "For 150 guests and 3 hours, with 2 cameras?",
                "A 2-day shoot for 250 to 300 people",
                "Is it 1.5 hours or 10 km away?",
                "We have served thousands of couples",
                "Flat 12, Building 7, 5th floor",
                "10 kids and 5 cars",
                // Dates, times and years.
                "Is it on 20 December 2026 at 6:30 pm?",
                "2026-12-20",
                "20/12/2026",
                "20.12.2026.",
                "20-12-26",
                "1/2/2027 or 02.02.2027?",
                "From 18:30 to 22:00",
                "We started in 1998",
                "New Year 2027!",
                "२० दिसंबर २०२६",
                "For the 2026-27 season",
                // Phone numbers.
                "+91 98765 43210",
                "+919876543210",
                "+91-98765-43210",
                "+1 (415) 555-2671",
                "9876543210",
                "98765 43210",
                "98765-43210",
                "98765 43220 or 98765 43215",
                "91 98765 43210",
                "987 654 3210",
                "9876 543210",
                "9876 543 210",
                "098765 43210",
                "080-41234567",
                "080 4123 4567",
                "(022) 2345 6789",
                "1800 123 4567",
                "1800-12-3456",
                "1800 1234567",
                "Call us on 98765 43210."
            })
    void passes(String reply) {
        assertThat(ReplyAmounts.states(reply)).as(reply).isFalse();
    }
}
