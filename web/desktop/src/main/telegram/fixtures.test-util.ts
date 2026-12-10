import type { TdObject } from '@opentune/shared/telegram/tdjson';

/**
 * TDLib objects as tdl hands them back ("_" for "@type", int64s as strings), for the tests.
 * Shapes as in td_api.tl for TDLib 1.8.70.
 */

export function tdFile(id: number, uniqueId: string, size: number, local: Partial<{ path: string; prefix: number; complete: boolean }> = {}): TdObject {
  return {
    _: 'file',
    id,
    size,
    expected_size: size,
    local: {
      _: 'localFile',
      path: local.path ?? '',
      can_be_downloaded: true,
      can_be_deleted: true,
      is_downloading_active: false,
      is_downloading_completed: local.complete ?? false,
      download_offset: 0,
      downloaded_prefix_size: local.prefix ?? 0,
      downloaded_size: local.prefix ?? 0,
    },
    remote: { _: 'remoteFile', id: `remote-${uniqueId}`, unique_id: uniqueId, is_uploading_active: false, is_uploading_completed: true, uploaded_size: size },
  };
}

export function audioMessage(
  chatId: number,
  id: number,
  date: number,
  a: { fileId: number; uniqueId: string; title?: string; performer?: string; fileName?: string; mime?: string; duration?: number; size?: number; cover?: boolean },
): TdObject {
  return {
    _: 'message',
    id,
    chat_id: chatId,
    date,
    content: {
      _: 'messageAudio',
      audio: {
        _: 'audio',
        duration: a.duration ?? 200,
        title: a.title ?? '',
        performer: a.performer ?? '',
        file_name: a.fileName ?? 'track.mp3',
        mime_type: a.mime ?? 'audio/mpeg',
        album_cover_minithumbnail: null,
        album_cover_thumbnail: a.cover
          ? { _: 'thumbnail', format: { _: 'thumbnailFormatJpeg' }, width: 320, height: 320, file: tdFile(a.fileId + 1000, `${a.uniqueId}-thumb`, 9000) }
          : null,
        external_album_covers: [],
        audio: tdFile(a.fileId, a.uniqueId, a.size ?? 5_000_000),
      },
      caption: { _: 'formattedText', text: '', entities: [] },
    },
  };
}

export function documentMessage(chatId: number, id: number, date: number, d: { fileId: number; uniqueId: string; fileName: string; mime: string; size?: number }): TdObject {
  return {
    _: 'message',
    id,
    chat_id: chatId,
    date,
    content: {
      _: 'messageDocument',
      document: { _: 'document', file_name: d.fileName, mime_type: d.mime, minithumbnail: null, thumbnail: null, document: tdFile(d.fileId, d.uniqueId, d.size ?? 30_000_000) },
      caption: { _: 'formattedText', text: '', entities: [] },
    },
  };
}

export const textMessage = (chatId: number, id: number, date: number): TdObject => ({
  _: 'message',
  id,
  chat_id: chatId,
  date,
  content: { _: 'messageText', text: { _: 'formattedText', text: 'hello', entities: [] } },
});
