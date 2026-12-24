package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.utils.UiText

open class AuthAPI
open class SyncAPI : AuthAPI() {
    /** What extensions read of a signed-in account's lists (their names and signatures are the real app's). */
    open class LibraryMetadata(open val allLibraryLists: List<LibraryList> = emptyList())
    open class LibraryList(open val name: UiText, open val items: List<com.lagradost.cloudstream3.SearchResponse> = emptyList())
}
/** The signed-in account of a sync service. The bridge has no accounts, so [AuthRepo.authUser] is always null. */
open class AuthUser
open class AuthRepo(open val api: AuthAPI) {
    open fun authUser(): AuthUser? = null
}
open class SyncRepo(override val api: SyncAPI) : AuthRepo(api) {
    open suspend fun library(): Result<SyncAPI.LibraryMetadata?> = Result.success(null)
}
open class AccountManager {
    companion object {
        val simklApi = SimklApi()
        val aniListApi = com.lagradost.cloudstream3.syncproviders.providers.AniListApi()
        val malApi = com.lagradost.cloudstream3.syncproviders.providers.MalApi()
        val kitsuApi = com.lagradost.cloudstream3.syncproviders.providers.KitsuApi()
    }
}
