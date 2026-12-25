package me.apika.apikaprobe.entity;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CrammingHandoffTest {

	@Test
	void aBatchCountsAsCompleteOnlyWhenTheKernelEchoedTheFirstId() {
		int firstId = 4711;

		// Kernel returned before writing anything: results of the previous
		// tick, which echo the same id, must not be accepted.
		CrammingHandoff.RESULT_BUF.putInt(0, firstId);
		CrammingHandoff.markResultsPending();
		assertFalse(CrammingHandoff.resultsComplete(firstId));

		// Kernel failed part way and zeroed the results.
		CrammingHandoff.markResultsPending();
		CrammingHandoff.RESULT_BUF.putInt(0, 0);
		assertFalse(CrammingHandoff.resultsComplete(firstId));

		// Kernel ran: slot 0 carries the echoed id.
		CrammingHandoff.markResultsPending();
		CrammingHandoff.RESULT_BUF.putInt(0, firstId);
		assertTrue(CrammingHandoff.resultsComplete(firstId));
	}
}
