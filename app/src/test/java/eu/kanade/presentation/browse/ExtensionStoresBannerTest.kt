package eu.kanade.presentation.browse

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.i18n.MR

class ExtensionStoresBannerTest {

    @Test
    fun `banner is visible when search query is null or blank`() {
        shouldShowExtensionStoresBanner(null).shouldBeTrue()
        shouldShowExtensionStoresBanner("").shouldBeTrue()
        shouldShowExtensionStoresBanner("   ").shouldBeTrue()
    }

    @Test
    fun `banner hides when a non-blank search query is active`() {
        shouldShowExtensionStoresBanner("manga").shouldBeFalse()
    }

    @Test
    fun `empty action emphasizes adding a store when none are configured`() {
        extensionStoresEmptyActionRes(0) shouldBe MR.strings.action_addExtensionStore
        extensionStoresEmptyActionRes(-1) shouldBe MR.strings.action_addExtensionStore
    }

    @Test
    fun `empty action uses stores label when at least one store exists`() {
        extensionStoresEmptyActionRes(1) shouldBe MR.strings.extensionStores
        extensionStoresEmptyActionRes(3) shouldBe MR.strings.extensionStores
    }
}
