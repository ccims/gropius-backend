package gropius.repository.attachment

import gropius.model.attachment.Attachment
import gropius.repository.GropiusRepository
import org.springframework.stereotype.Repository

/**
 * Repository for [Attachment]
 */
@Repository
interface AttachmentRepository : GropiusRepository<Attachment, String>
