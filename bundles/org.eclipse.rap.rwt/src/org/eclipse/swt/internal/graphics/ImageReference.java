/*******************************************************************************
 * Copyright (c) 2026 EclipseSource and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * http://www.eclipse.org/legal/epl-v10.html
 ******************************************************************************/
package org.eclipse.swt.internal.graphics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.rap.rwt.service.UISession;
import org.eclipse.rap.rwt.service.UISessionEvent;
import org.eclipse.rap.rwt.service.UISessionListener;


/**
 * The reference that an image holds on its generated resource (see {@link InternalImageFactory}).
 * <p>
 * It is given back once: when the image is disposed or, at the latest, when the session that
 * created the image is destroyed. The second case covers the images that the application never
 * disposes: their resource stays registered as long as the session lives, and no longer.
 * </p>
 * <p>
 * <b>IMPORTANT:</b> This class is <em>not</em> part of the public RAP API.
 * </p>
 */
public final class ImageReference {

  private static final String SESSION_ATTRIBUTE = ImageReference.class.getName() + "#session";

  private final InternalImageFactory factory;
  private final InternalImage internalImage;
  private final AtomicBoolean held;
  private final SessionReferences sessionReferences;

  /**
   * Wraps a reference already acquired from the factory.
   *
   * @param uiSession the session that created the image, that gives the reference back when it is
   *          destroyed; <code>null</code> if there is none, and the reference is given back only by
   *          {@link #release()}
   */
  public static ImageReference create( InternalImageFactory factory,
                                       InternalImage internalImage,
                                       UISession uiSession )
  {
    ImageReference result = new ImageReference( factory, internalImage, getSessionReferences( uiSession ) );
    if( result.sessionReferences != null ) {
      result.sessionReferences.add( result );
    }
    return result;
  }

  private ImageReference( InternalImageFactory factory,
                          InternalImage internalImage,
                          SessionReferences sessionReferences )
  {
    this.factory = factory;
    this.internalImage = internalImage;
    this.sessionReferences = sessionReferences;
    held = new AtomicBoolean( true );
  }

  /**
   * Gives the reference back. Only the first call does it: the image may be disposed after its
   * session has given the reference back, and an image disposed twice releases once.
   */
  public void release() {
    if( held.compareAndSet( true, false ) ) {
      if( sessionReferences != null ) {
        sessionReferences.remove( this );
      }
      factory.releaseInternalImage( internalImage );
    }
  }

  public boolean isHeld() {
    return held.get();
  }

  private static SessionReferences getSessionReferences( UISession uiSession ) {
    if( uiSession == null ) {
      return null;
    }
    synchronized( uiSession ) {
      SessionReferences result = ( SessionReferences )uiSession.getAttribute( SESSION_ATTRIBUTE );
      if( result == null ) {
        result = new SessionReferences();
        // a session that is being destroyed takes no listeners: the image is released only by its dispose
        if( !uiSession.addUISessionListener( result ) ) {
          return null;
        }
        uiSession.setAttribute( SESSION_ATTRIBUTE, result );
      }
      return result;
    }
  }

  /**
   * The references held by the images of a session, given back when the session is destroyed.
   * <p>
   * The set is not serialized with the session: a session restored from a stream starts without
   * it, and the images it restores give their reference back only when they are disposed.
   * </p>
   */
  private static final class SessionReferences implements UISessionListener {

    private transient Set<ImageReference> references;

    synchronized void add( ImageReference reference ) {
      getReferences().add( reference );
    }

    synchronized void remove( ImageReference reference ) {
      getReferences().remove( reference );
    }

    // to be called holding the lock
    private Set<ImageReference> getReferences() {
      if( references == null ) {
        references = Collections.newSetFromMap( new IdentityHashMap<>() );
      }
      return references;
    }

    @Override
    public void beforeDestroy( UISessionEvent event ) {
      List<ImageReference> remaining;
      synchronized( this ) {
        remaining = new ArrayList<>( getReferences() );
        getReferences().clear();
      }
      for( ImageReference reference : remaining ) {
        reference.release();
      }
    }
  }
}
