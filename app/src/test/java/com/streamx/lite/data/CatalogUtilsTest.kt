package com.streamx.lite.data

import com.streamx.lite.ui.CategoryAdapter
import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogUtilsTest {

    @Test
    fun `normalizeForSearch strips diacritics and lowercases`() {
        assertEquals("acao e aventura", IptvDatabase.normalizeForSearch("Ação e Aventura"))
        assertEquals("sao paulo fc", IptvDatabase.normalizeForSearch("São Paulo FC"))
        assertEquals("series dramaticas", IptvDatabase.normalizeForSearch("Séries Dramáticas"))
    }

    @Test
    fun `detectChannelQualityTier ranks 4K FHD HD SD accurately`() {
        assertEquals(4, IptvDatabase.detectChannelQualityTier("BR | GLOBO SP 4K UHD"))
        assertEquals(3, IptvDatabase.detectChannelQualityTier("SPORTV 1 FHD"))
        assertEquals(3, IptvDatabase.detectChannelQualityTier("ESPN BRASIL 1080p"))
        assertEquals(2, IptvDatabase.detectChannelQualityTier("SBT HD"))
        assertEquals(1, IptvDatabase.detectChannelQualityTier("BAND SD"))
        assertEquals(0, IptvDatabase.detectChannelQualityTier("CULTURA"))
    }

    @Test
    fun `normalizeChannelBaseKey groups same channel across quality and suffix variants`() {
        val k1 = IptvDatabase.normalizeChannelBaseKey("BR | SPORTV 2 4K UHD")
        val k2 = IptvDatabase.normalizeChannelBaseKey("SPORTV 2 FHD H265 [ALT]")
        val k3 = IptvDatabase.normalizeChannelBaseKey("BR: SporTV 2 HD (Backup)")
        assertEquals("SPORTV 2", k1)
        assertEquals(k1, k2)
        assertEquals(k1, k3)
    }

    @Test
    fun `cleanCategoryDisplayName strips noisy provider prefixes`() {
        assertEquals("ESPORTES", CategoryAdapter.cleanCategoryDisplayName("BR | CANAIS - ESPORTES"))
        assertEquals("FILMES LANÇAMENTOS", CategoryAdapter.cleanCategoryDisplayName("[BRASIL] | FILMES LANÇAMENTOS"))
        assertEquals("Notícias", CategoryAdapter.cleanCategoryDisplayName("Notícias"))
    }
}
