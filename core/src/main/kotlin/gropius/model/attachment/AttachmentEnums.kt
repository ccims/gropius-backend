package gropius.model.attachment

import com.expediagroup.graphql.generator.annotations.GraphQLDescription

@GraphQLDescription("State of the content of an Attachment")
enum class AttachmentState {
    @GraphQLDescription("The content was not stored yet")
    PENDING,

    @GraphQLDescription("The content can be downloaded")
    STORED,

    @GraphQLDescription("The content could not be fetched from the IMS, see the reason")
    MISSING,

    @GraphQLDescription("The content was removed: by a person, or because no text referred to it any more")
    REMOVED
}

@GraphQLDescription("Why the content of an Attachment is missing, or was not taken by an IMS")
enum class AttachmentReason {
    @GraphQLDescription("Larger than allowed")
    TOO_LARGE,

    @GraphQLDescription("The type of the content is not allowed")
    TYPE_NOT_ALLOWED,

    @GraphQLDescription("The file does not exist (any more)")
    NOT_FOUND,

    @GraphQLDescription("The sync account may not read or upload the file")
    NO_ACCESS,

    @GraphQLDescription("A limit on the number or total size of files was reached")
    QUOTA,

    @GraphQLDescription("The IMS has no way to do it")
    UNSUPPORTED,

    @GraphQLDescription("Temporary failure, tried again later")
    UNAVAILABLE
}

@GraphQLDescription("State of an Attachment in one IMSProject")
enum class AttachmentLinkState {
    @GraphQLDescription("An upload was started; the file may or may not be there")
    UPLOADING,

    @GraphQLDescription("The file is there")
    ACTIVE,

    @GraphQLDescription("The file is not there; texts link to Gropius instead")
    FAILED
}
