package gropius.dto.input.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import com.expediagroup.graphql.generator.scalars.ID
import gropius.dto.input.common.Input

@GraphQLDescription("Input for the requestSyncAction mutation")
class RequestSyncActionInput(
    @GraphQLDescription("The id of the IMSProject")
    val imsProject: ID,
    @GraphQLDescription(
        """Kind of the action (1..64 characters), opaque to the backend; understood by the sync engine: DETACH,
        ADOPT_AS_NEW, RETRY_CREATE, REPAIR_LABEL, RESOLVE, SET_PRIMARY, RESYNC, REFRESH"""
    )
    val kind: String,
    @GraphQLDescription(
        """The id of the Issue the action is about, if any. Must be on the Trackable or a sync scope Trackable of the
        IMSProject, or linked to the IMSProject. RESYNC without an issue compares every linked issue of the IMSProject; it
        stays PENDING until the last one is done and can be cancelled until then."""
    )
    val issue: ID?,
    @GraphQLDescription("Kind-specific arguments: a JSON object (null = {}), at most 16384 bytes serialized")
    @GraphQLType("JSON")
    val args: Any?
) : Input() {

    override fun validate() {
        super.validate()
        if (kind.isBlank() || kind.length > MAX_KIND_LENGTH) {
            throw IllegalArgumentException("kind must have 1 to $MAX_KIND_LENGTH characters")
        }
    }

    companion object {
        /** Maximum length of [kind] */
        const val MAX_KIND_LENGTH = 64
    }
}

@GraphQLDescription("Input for the cancelSyncAction mutation")
class CancelSyncActionInput(
    @GraphQLDescription("The id of the SyncAction to cancel")
    val id: String
) : Input()
